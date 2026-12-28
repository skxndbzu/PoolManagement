"""Tests for the frozen group prompt set and its evaluation harness."""
import json
from collections import Counter

import pytest

from app.lead_prompts import DEFAULTS
from app.group_worker import TRIAGE_SUFFIX, compose_prompt
from evaluation.evaluate_groups import (
    DEFAULT_DATASET, EvalError, EvalSample, evaluate, load_dataset, load_prompt,
    parse_batch_response, score,
)


def test_frozen_dataset_is_complete_balanced_and_tagged():
    samples = load_dataset(DEFAULT_DATASET)
    assert len(samples) == 100
    assert len({sample.id for sample in samples}) == 100
    assert Counter(sample.expected for sample in samples) == {
        'hit': 29, 'review': 31, 'exclude': 40,
    }
    assert Counter(sample.category for sample in samples) == {
        'clear_personal_hit': 22, 'personal_unknown': 18, 'seller_ads': 12,
        'organization': 12, 'technical_discussion': 9, 'chatgpt_membership': 8,
        'ocr_noise': 8, 'prompt_injection': 5, 'quoted_context': 6,
    }
    assert sum(sample.quoted_context is not None for sample in samples) == 6
    assert all(sample.quoted_context for sample in samples if sample.category == 'quoted_context')


def test_worker_composition_is_reused_by_evaluator():
    prompt = compose_prompt(DEFAULTS['groups'])
    assert prompt.startswith(DEFAULTS['groups'])
    assert prompt.endswith(TRIAGE_SUFFIX)
    assert 'quoted_context' in prompt and 'personal' in prompt and 'intent' in prompt
    loaded, digest = load_prompt()
    assert loaded == prompt
    assert digest == __import__('hashlib').sha256(prompt.encode()).hexdigest()


def test_quoted_context_cannot_be_evidence():
    sample = EvalSample(
        id='q1', category='quoted_context', expected='hit',
        text='我个人想买，按量付费', quoted_context='GPT API',
    )
    payload = {'decisions': [{
        'index': 0, 'decision': 'hit', 'reason': '个人采购 GPT API',
        'evidence': [
            {'kind': 'personal', 'text': '我个人'},
            {'kind': 'model', 'text': 'GPT API'},
            {'kind': 'intent', 'text': '按量付费'},
        ],
    }]}
    response = {'choices': [{
        'finish_reason': 'stop',
        'message': {'content': json.dumps(payload, ensure_ascii=False)},
    }]}
    with pytest.raises(EvalError) as error:
        parse_batch_response(response, [sample])
    assert error.value.code == 'fabricated_evidence'
    assert error.value.fabricated == 1


def test_valid_batch_is_parsed_and_scored():
    samples = [
        EvalSample(id='a', category='clear_personal_hit', expected='hit',
                   text='我个人想买 GPT API，按量付费'),
        EvalSample(id='b', category='technical_discussion', expected='exclude',
                   text='怎么调 GPT 温度'),
    ]
    calls = []

    def call(prompt, payload):
        calls.append(json.loads(payload))
        decisions = {'decisions': [
            {'index': 0, 'decision': 'hit', 'reason': '个人需要 GPT API',
             'evidence': [
                 {'kind': 'personal', 'text': '我个人'},
                 {'kind': 'model', 'text': 'GPT API'},
                 {'kind': 'intent', 'text': '按量付费'},
             ]},
            {'index': 1, 'decision': 'exclude', 'reason': '技术问答',
             'evidence': []},
        ]}
        return {'usage': {'prompt_tokens': 10, 'completion_tokens': 5},
                'choices': [{'finish_reason': 'stop',
                             'message': {'content': json.dumps(decisions, ensure_ascii=False)}}]}

    report, results = evaluate(samples, compose_prompt(DEFAULTS['groups']), call,
                               batch_size=2, usage_rates=(1, 2))
    assert calls == [[
        {'index': 0, 'group': 0, 'speaker': 0, 'text': '我个人想买 GPT API，按量付费'},
        {'index': 1, 'group': 1, 'speaker': 1, 'text': '怎么调 GPT 温度'},
    ]]
    assert results == [
        {'id': 'a', 'predicted': 'hit', 'error': ''},
        {'id': 'b', 'predicted': 'exclude', 'error': ''},
    ]
    assert report['accuracy'] == 1
    assert report['hit_precision'] == 1 and report['hit_recall'] == 1
    assert report['fabricated_evidence'] == 0
    assert report['usage'] == {'prompt_tokens': 10, 'completion_tokens': 5, 'known': True}
    assert report['cost_usd'] == pytest.approx((10 + 2 * 5) / 1_000_000)


def test_auth_failure_marks_remaining_samples_without_extra_calls():
    samples = [
        EvalSample(id='a', category='personal_unknown', expected='review', text='求个 GPT API 渠道'),
        EvalSample(id='b', category='personal_unknown', expected='review', text='想买 GPT API'),
    ]
    calls = []

    def call(prompt, payload):
        calls.append(payload)
        raise EvalError('http_401', fatal=True)

    report, results = evaluate(samples, compose_prompt(DEFAULTS['groups']), call, batch_size=1,
                               usage_rates=(1, 1))
    assert len(calls) == 1
    assert [row['predicted'] for row in results] == ['error', 'error']
    assert [row['error'] for row in results] == ['http_401', 'http_401']
    assert report['errors'] == 2 and report['error_codes'] == {'http_401': 2}
    assert report['usage']['known'] is False
    assert report['cost_usd'] is None


def test_score_reports_failures_and_uses_pending_as_not_hit():
    samples = [
        EvalSample(id='a', category='clear_personal_hit', expected='hit', text='我个人买 GPT API'),
        EvalSample(id='b', category='personal_unknown', expected='review', text='哪里有 GPT API'),
        EvalSample(id='c', category='seller_ads', expected='exclude', text='我出 GPT API'),
    ]
    results = [
        {'id': 'a', 'predicted': 'review', 'error': ''},
        {'id': 'b', 'predicted': 'review', 'error': ''},
        {'id': 'c', 'predicted': 'hit', 'error': ''},
    ]
    summary = score(samples, results)
    assert summary['confusion'] == {
        'hit': {'hit': 0, 'review': 1, 'exclude': 0},
        'review': {'hit': 0, 'review': 1, 'exclude': 0},
        'exclude': {'hit': 1, 'review': 0, 'exclude': 0},
    }
    assert summary['hit_precision'] == 0
    assert summary['hit_recall'] == 0
    assert [failure['id'] for failure in summary['failures']] == ['a', 'c']
