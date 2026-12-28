"""Offline gate and provider harness for the narrow group GPT-API prompt.

The script never calls a provider unless --run is given. It uses the same
compose_prompt/Result path as app.group_worker, validates every evidence
substring against the untrusted text (never quoted_context), and records
provider usage without storing API keys or message bodies in the report.
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import time
from typing import Literal
from urllib.parse import urlsplit

import httpx
from pydantic import Field, ValidationError, field_validator

from app.group_worker import Result, compose_prompt
from app.lead_prompts import DEFAULTS
from app.schemas import Strict

LABELS = ('hit', 'review', 'exclude')
DEFAULT_DATASET = Path(__file__).with_name('groups-v1.jsonl')


class EvalSample(Strict):
    id: str = Field(pattern=r'^[A-Za-z0-9_-]{1,64}$')
    category: str = Field(pattern=r'^[a-z][a-z0-9_]{0,63}$')
    expected: Literal['hit', 'review', 'exclude']
    text: str = Field(min_length=1, max_length=4000)
    quoted_context: str | None = Field(default=None, max_length=4000)

    @field_validator('text', 'quoted_context')
    @classmethod
    def no_nul_or_blank(cls, value):
        if value is not None and (not value.strip() or '\x00' in value):
            raise ValueError('sample text must be nonblank and NUL-free')
        return value


class EvalError(Exception):
    def __init__(self, code, *, fabricated=0, fatal=False):
        super().__init__(code)
        self.code = code
        self.fabricated = fabricated
        self.fatal = fatal


def load_dataset(path):
    path = Path(path)
    samples = []
    seen_ids = set()
    seen_text = set()
    for lineno, line in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
        if not line.strip():
            continue
        try:
            sample = EvalSample.model_validate_json(line)
        except ValidationError:
            raise ValueError(f'{path.name}:{lineno}: invalid evaluation sample') from None
        if sample.id in seen_ids or sample.text in seen_text:
            raise ValueError(f'{path.name}:{lineno}: duplicate sample id or text')
        seen_ids.add(sample.id)
        seen_text.add(sample.text)
        samples.append(sample)
    if not samples:
        raise ValueError('evaluation dataset is empty')
    return samples


def dataset_sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def load_prompt(path=None):
    base = Path(path).read_text(encoding='utf-8') if path else DEFAULTS['groups']
    if not base.strip():
        raise ValueError('prompt is empty')
    prompt = compose_prompt(base)
    return prompt, hashlib.sha256(prompt.encode()).hexdigest()


def build_payload(samples):
    entries = []
    for index, sample in enumerate(samples):
        item = {'index': index, 'group': index, 'speaker': index, 'text': sample.text}
        if sample.quoted_context:
            item['quoted_context'] = sample.quoted_context[:300]
        entries.append(json.dumps(item, ensure_ascii=False, separators=(',', ':')))
    return '[' + ','.join(entries) + ']'


def parse_batch_response(data, samples):
    try:
        choice = data['choices'][0]
        finish = choice.get('finish_reason')
    except (KeyError, IndexError, TypeError):
        raise EvalError('missing_choice') from None
    if finish == 'length':
        raise EvalError('truncated')
    if finish != 'stop':
        raise EvalError('incomplete')
    try:
        raw = choice['message']['content']
        if not isinstance(raw, str):
            raise ValueError('non-string content')
        result = Result.model_validate_json(raw)
    except (KeyError, TypeError, ValueError, ValidationError):
        raise EvalError('invalid_schema') from None
    if len(result.decisions) != len(samples):
        raise EvalError('incomplete_decisions')
    decisions = {}
    fabricated = 0
    for decision in result.decisions:
        if decision.index >= len(samples) or decision.index in decisions:
            raise EvalError('invalid_index')
        for item in decision.evidence:
            if item.text not in samples[decision.index].text:
                fabricated += 1
        decisions[decision.index] = decision
    if fabricated:
        raise EvalError('fabricated_evidence', fabricated=fabricated)
    if decisions.keys() != set(range(len(samples))):
        raise EvalError('incomplete_decisions')
    return [decisions[index] for index in range(len(samples))]


def validate_usage(value):
    if not isinstance(value, dict):
        return None
    prompt = value.get('prompt_tokens')
    completion = value.get('completion_tokens')
    if type(prompt) is not int or type(completion) is not int or prompt < 0 or completion < 0:
        return None
    return {'prompt_tokens': prompt, 'completion_tokens': completion}


def score(samples, results):
    """Aggregate decisions; an error result counts as a failed prediction."""
    confusion = {actual: {predicted: 0 for predicted in LABELS} for actual in LABELS}
    errors = Counter()
    for sample, result in zip(samples, results, strict=True):
        predicted = result.get('predicted')
        if predicted in LABELS:
            confusion[sample.expected][predicted] += 1
        else:
            errors[result.get('error') or 'unknown'] += 1
    true_hit = sum(1 for sample in samples if sample.expected == 'hit')
    predicted_hit = sum(1 for result in results if result.get('predicted') == 'hit')
    true_positive = sum(1 for sample, result in zip(samples, results, strict=True)
                       if sample.expected == 'hit' and result.get('predicted') == 'hit')
    predicted_errors = sum(1 for result in results if result.get('predicted') not in LABELS)
    correct = sum(1 for sample, result in zip(samples, results, strict=True)
                  if result.get('predicted') == sample.expected)
    return {
        'confusion': confusion,
        'accuracy': correct / len(samples),
        'hit_precision': true_positive / predicted_hit if predicted_hit else None,
        'hit_recall': true_positive / true_hit if true_hit else None,
        'errors': predicted_errors,
        'error_codes': dict(errors),
        'failures': [{'id': sample.id, 'expected': sample.expected,
                      'predicted': result.get('predicted', 'error'),
                      'error': result.get('error') or ''}
                     for sample, result in zip(samples, results, strict=True)
                     if result.get('predicted') != sample.expected],
    }


def evaluate(samples, prompt, call, *, batch_size=1, usage_rates=None):
    results = []
    usage_totals = {'prompt_tokens': 0, 'completion_tokens': 0}
    usage_known = True
    api_calls = 0
    fabricated = 0
    started = time.monotonic()
    for start in range(0, len(samples), batch_size):
        batch = samples[start:start + batch_size]
        payload = build_payload(batch)
        api_calls += 1
        try:
            response = call(prompt, payload)
        except EvalError as exc:
            usage_known = False
            results.extend(dict(id=sample.id, predicted='error', error=exc.code) for sample in batch)
            if exc.fatal:
                remaining = samples[start + len(batch):]
                results.extend(dict(id=sample.id, predicted='error', error=exc.code)
                               for sample in remaining)
                break
            continue
        except Exception:
            usage_known = False
            results.extend(dict(id=sample.id, predicted='error', error='transport_or_parse')
                           for sample in batch)
            continue
        used = validate_usage(response.get('usage') if isinstance(response, dict) else None)
        if used is None:
            usage_known = False
        else:
            usage_totals['prompt_tokens'] += used['prompt_tokens']
            usage_totals['completion_tokens'] += used['completion_tokens']
        try:
            decisions = parse_batch_response(response, batch)
        except EvalError as exc:
            fabricated += exc.fabricated
            results.extend(dict(id=sample.id, predicted='error', error=exc.code) for sample in batch)
            if exc.fatal:
                remaining = samples[start + len(batch):]
                results.extend(dict(id=sample.id, predicted='error', error=exc.code)
                               for sample in remaining)
                break
        except Exception:
            results.extend(dict(id=sample.id, predicted='error', error='transport_or_parse')
                           for sample in batch)
        else:
            results.extend(dict(id=sample.id, predicted=decision.decision, error='')
                           for sample, decision in zip(batch, decisions))
    cost = None
    if usage_rates is not None and usage_known:
        input_rate, output_rate = usage_rates
        cost = ((usage_totals['prompt_tokens'] * input_rate
                 + usage_totals['completion_tokens'] * output_rate) / 1_000_000)
    report = {
        'schema': 'huoke-group-eval-v1',
        'generated_at': datetime.now(timezone.utc).isoformat(),
        'dataset_samples': len(samples),
        'batch_size': batch_size,
        'api_calls': api_calls,
        'elapsed_ms': int((time.monotonic() - started) * 1000),
        'usage': {**usage_totals, 'known': usage_known},
        'cost_usd': cost,
        'cost_note': 'null means usage or prices are unknown; it does not mean zero',
        'fabricated_evidence': fabricated,
    }
    report.update(score(samples, results))
    return report, results


def call_provider(base_url, model, api_key, prompt, payload, *, max_tokens, timeout):
    url = base_url.rstrip('/') + '/chat/completions'
    response = httpx.post(url, timeout=timeout,
                          headers={'Authorization': 'Bearer ' + api_key},
                          json={'model': model, 'max_tokens': max_tokens,
                                'response_format': {'type': 'json_object'},
                                'messages': [{'role': 'system', 'content': prompt},
                                             {'role': 'user', 'content': payload}]})
    if response.status_code in (401, 403, 404):
        raise EvalError(f'http_{response.status_code}', fatal=True)
    if response.status_code == 413:
        raise EvalError('context_limit')
    if response.status_code != 200:
        raise EvalError(f'http_{response.status_code}')
    try:
        return response.json()
    except ValueError:
        raise EvalError('invalid_response_json') from None


def run(samples, prompt, call, *, batch_size, usage_rates):
    report, results = evaluate(samples, prompt, call, batch_size=batch_size, usage_rates=usage_rates)
    return report, results


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dataset', type=Path, default=DEFAULT_DATASET)
    parser.add_argument('--prompt-file', type=Path,
                        help='editable base prompt exported from the workbench; defaults to DEFAULTS[groups]')
    parser.add_argument('--run', action='store_true', help='actually call the configured provider (default: validate only)')
    parser.add_argument('--base-url', default=os.environ.get('LLM_BASE_URL', ''))
    parser.add_argument('--model', default=os.environ.get('LLM_MODEL', ''))
    parser.add_argument('--api-key-env', default='LLM_API_KEY')
    parser.add_argument('--batch-size', type=int, default=1)
    parser.add_argument('--limit', type=int)
    parser.add_argument('--max-tokens', type=int, default=3000)
    parser.add_argument('--timeout', type=float, default=180)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args(argv)
    if args.batch_size < 1 or args.batch_size > 20:
        parser.error('--batch-size must be between 1 and 20')
    samples = load_dataset(args.dataset)
    selected = samples[:args.limit] if args.limit is not None else samples
    prompt, prompt_hash = load_prompt(args.prompt_file)
    base_report = {
        'mode': 'run' if args.run else 'validate_only',
        'dataset': {'path': args.dataset.name, 'samples': len(samples),
                    'selected': len(selected), 'sha256': dataset_sha256(args.dataset),
                    'complete': len(selected) == len(samples)},
        'prompt': {'source': str(args.prompt_file) if args.prompt_file else 'default',
                   'sha256': prompt_hash, 'schema': 'group-decisions-v1'},
        'expected_counts': dict(Counter(sample.expected for sample in selected)),
    }
    if not args.run:
        report = {**base_report, 'api_calls_required': -(-len(selected) // args.batch_size),
                  'note': 'validation only; no network request made'}
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0
    url = urlsplit(args.base_url)
    if url.scheme != 'https' or not url.hostname or url.username or url.password:
        parser.error('--base-url must be an HTTPS URL without embedded credentials')
    api_key = os.environ.get(args.api_key_env, '')
    if not args.model or not api_key:
        parser.error('model and API key env are required for --run')
    input_price = os.environ.get('LLM_INPUT_PER_MILLION')
    output_price = os.environ.get('LLM_OUTPUT_PER_MILLION')
    rates = None
    if input_price is not None and output_price is not None:
        try:
            rates = (float(input_price), float(output_price))
        except ValueError:
            parser.error('LLM_INPUT_PER_MILLION and LLM_OUTPUT_PER_MILLION must be numeric')
        if rates[0] < 0 or rates[1] < 0:
            parser.error('token prices must not be negative')
    def call_text(prompt, payload):
        return call_provider(args.base_url, args.model, api_key, prompt, payload,
                             max_tokens=args.max_tokens, timeout=args.timeout)
    report, results = run(selected, prompt, call_text, batch_size=args.batch_size, usage_rates=rates)
    report = {**base_report, **report}
    report['dataset']['selected'] = len(selected)
    report['model'] = args.model
    report['provider_host'] = url.hostname
    report['complete_dataset'] = len(selected) == len(samples)
    report['selected_samples'] = results if args.limit is not None else None
    if args.output:
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({k: v for k, v in report.items() if k != 'selected_samples'},
                     ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
