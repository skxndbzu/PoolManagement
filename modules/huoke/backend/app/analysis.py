import hashlib
import json
import httpx
from pydantic import ValidationError
from sqlalchemy import select
from .config import settings
from .db import Session, Lead, AnalysisCall, locked_control, event
from .schemas import Analysis
from .providers import model_settings, validate_endpoint
from .market import market_view, public_profile, apply_ai_market
from .profile_research import research_profile, model_profile
from .prospecting import intent

PROMPT_VERSION = 'evidence-v5-public-context'
from .lead_prompts import current_prompt


def configured():
    c = model_settings()
    scheme_ok = c.llm_base_url.startswith('https://') or (getattr(c, 'provider_allow_http', False) and c.llm_base_url.startswith('http://'))
    return bool(scheme_ok and c.llm_api_key and c.llm_model)


def source_context(title, text):
    excerpt = text[:6000]
    for quote in intent(title, text)['evidence']:
        if quote in excerpt:
            continue
        if quote in title:
            return excerpt + '\n\n' + title[:250]
        offset = text.find(quote)
        if offset >= 0:
            return excerpt + '\n\n' + text[max(0, offset - 100):offset + len(quote) + 100]
    return excerpt


def record_usage(call, usage):
    if all(type(usage.get(k)) is int and usage[k] >= 0 for k in ('prompt_tokens', 'completion_tokens')):
        call.input_tokens, call.output_tokens = usage['prompt_tokens'], usage['completion_tokens']


def analyze(lead_id, automatic=False):
    cfg = model_settings()
    if not configured():
        raise ValueError('模型地址、密钥、模型名未配置；规则初筛不冒充 AI 分析')
    profile = research_profile(lead_id)
    with Session.begin() as s:
        control = locked_control(s)
        prompt, revision = current_prompt(s, 'public')
        lead = s.get(Lead, lead_id)
        if not lead:
            raise ValueError('客户不存在')
        market = market_view(s, lead)
        if automatic and market['manual']:
            raise ValueError('已有人工市场判断，跳过自动分析')
        if lead.source_key.startswith('v2ex:') and market['profile'].get('status') == 'public_profile':
            profile = {key: market['profile'].get(key, '') for key in ('status', 'url', 'location')}
        originals = (lead.title, lead.text)
        payload = {'untrusted_source': source_context(*originals), 'published_at': lead.published_at, 'product': control.product,
                   'target_market': '中国国内用户、企业和团队；服务对象，不推断国籍',
                   'owner_market_evidence': {'reason': market['reason'], 'evidence': market['evidence']} if market['manual'] else {},
                   'untrusted_public_profile': model_profile(profile)}
        user = json.dumps(payload, ensure_ascii=False, separators=(',', ':'))
        key = hashlib.sha256(json.dumps([payload, cfg.llm_base_url, cfg.llm_model, PROMPT_VERSION if revision == 0 else [PROMPT_VERSION, revision, prompt], getattr(cfg, 'provider_version', 0)], sort_keys=True).encode()).hexdigest()
        cached = s.scalar(select(AnalysisCall).where(AnalysisCall.cache_key == key))
        if cached:
            if cached.status == 'success':
                lead.analysis = cached.result
                apply_ai_market(s, lead, cached.result.get('market'), profile)
                return {'cached': True, 'analysis': cached.result}
            raise ValueError('该分析已有在途/异常记录，请人工核查调用记录后处理，不自动重复调用')
        call = AnalysisCall(cache_key=key, lead_id=lead_id, model=cfg.llm_model, reserved_usd=0)
        s.add(call)
        s.flush()
        call_id = call.id
    try:
        if getattr(cfg, 'provider_id', None):
            validate_endpoint(cfg.llm_base_url, cfg.provider_allow_http)
        response = httpx.post(cfg.llm_base_url.rstrip('/') + '/chat/completions', timeout=45,
            headers={'Authorization': f'Bearer {cfg.llm_api_key}'},
            json={'model': cfg.llm_model, 'messages': [{'role': 'system', 'content': prompt}, {'role': 'user', 'content': user}],
                  'max_tokens': 700, 'response_format': {'type': 'json_object'}})
        response.raise_for_status()
        raw = response.json()
        # Record provider usage even when content validation fails afterwards.
        usage = raw.get('usage', {})
        with Session.begin() as s:
            call = s.get(AnalysisCall, call_id)
            record_usage(call, usage)
        choice = raw['choices'][0]
        if choice.get('finish_reason') == 'length':
            raise ValueError('truncated_model_output')
        result = Analysis.model_validate_json(choice['message']['content']).model_dump()
        def in_source(quote):
            return quote in payload['untrusted_source'] and any(quote in part for part in originals)

        if not result['evidence'] or any(not in_source(quote) for quote in result['evidence']):
            raise ValueError('模型证据不在原文')
        assessment = result.get('market')
        if assessment:
            allowed = [payload['untrusted_public_profile'].get(k, '') for k in ('location','company','bio','self_description')]
            if any(not quote.strip() or (not in_source(quote) and not any(quote in text for text in allowed)) for quote in assessment['evidence']):
                raise ValueError('市场判断证据不在原文或公开资料')
            if assessment['status'] == 'assessed' and (assessment['score'] is None or not assessment['evidence']):
                raise ValueError('市场分数必须有来源证据')
        result.update(method='ai', version=PROMPT_VERSION, prompt_revision=revision, model=cfg.llm_model, contact_permission='unknown')
        with Session.begin() as s:
            locked_control(s)
            s.get(Lead, lead_id).analysis = result
            apply_ai_market(s, s.get(Lead, lead_id), assessment, profile)
            call = s.get(AnalysisCall, call_id)
            call.status, call.result = 'success', result
            event(s, 'ai_analysis', lead_id, call_id=call_id)
            if getattr(cfg, 'provider_id', None):
                from .db import ModelProvider
                p = s.get(ModelProvider, cfg.provider_id)
                if p and p.version == cfg.provider_version:
                    p.analysis_verified = True
        return {'cached': False, 'analysis': result}
    except Exception as exc:
        with Session.begin() as s:
            call = s.get(AnalysisCall, call_id)
            call.status = 'unknown_or_invalid'
            detail = {}
            if isinstance(exc, ValidationError):
                detail['validation'] = [{'field': '.'.join(map(str, e['loc']))[:100], 'type': e['type']}
                                        for e in exc.errors()[:10]]
            event(s, 'ai_failure', lead_id, call_id=call_id, error=type(exc).__name__, **detail)
        raise ValueError('模型调用失败或证据校验未通过') from None
