"""Guarded one-time migration of the production group prompt.

Dry-run is the default. Applying is deliberately limited to the exact legacy
prompt version/hash found in production; it preserves that text as a snapshot
before writing the narrow default prompt. No prompt text is printed.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys

from sqlalchemy import inspect as sa_inspect
from sqlalchemy import select
from sqlalchemy.exc import OperationalError, ProgrammingError

from .db import PromptRevision, Session, SourcePolicy, event, locked_control
from .lead_prompts import DEFAULTS, current_prompt, keep_revision

SCOPE = 'groups'
LEGACY_VERSION = 6
LEGACY_MD5 = '33ba3de1cc403b5cc223212ab8a92500'


def _md5(text):
    return hashlib.md5(text.encode('utf-8')).hexdigest()


def inspect_group_prompt(s, *, legacy_version=LEGACY_VERSION, legacy_md5=LEGACY_MD5,
                         target_text=None):
    target = DEFAULTS[SCOPE] if target_text is None else target_text
    row = s.get(SourcePolicy, 'prompt:' + SCOPE)
    text, version = current_prompt(s, SCOPE)
    digest = _md5(text)
    if row is None and text == target:
        status = 'already_target'
    elif row is not None and text == target:
        status = 'already_target'
    elif row is not None and version == legacy_version and digest == legacy_md5:
        status = 'migration_required'
    else:
        status = 'unexpected'
    return {'status': status, 'version': version, 'md5': digest,
            'legacy_version': legacy_version, 'legacy_md5': legacy_md5,
            'target_md5': _md5(target), 'target_chars': len(target)}


def apply_group_prompt(s, *, legacy_version=LEGACY_VERSION, legacy_md5=LEGACY_MD5,
                       target_text=None):
    target = DEFAULTS[SCOPE] if target_text is None else target_text
    locked_control(s)
    state = inspect_group_prompt(s, legacy_version=legacy_version,
                                 legacy_md5=legacy_md5, target_text=target)
    if state['status'] == 'already_target':
        return {**state, 'applied': False}
    if state['status'] != 'migration_required':
        raise ValueError('group prompt is not the expected legacy version/hash; refusing to overwrite')
    row = s.get(SourcePolicy, 'prompt:' + SCOPE)
    text, version = current_prompt(s, SCOPE)
    old_revision = s.scalar(select(PromptRevision).where(
        PromptRevision.scope == SCOPE, PromptRevision.version == version))
    if old_revision is not None and old_revision.text != text:
        raise ValueError('current prompt history snapshot conflicts; refusing to overwrite')
    keep_revision(s, SCOPE, version, text, 'snapshot')
    new_version = version + 1
    if s.scalar(select(PromptRevision).where(
            PromptRevision.scope == SCOPE, PromptRevision.version == new_version)):
        raise ValueError('target prompt revision already exists; refusing to overwrite')
    row.version = new_version
    row.options = {**(row.options or {}), 'text': target}
    s.add(PromptRevision(scope=SCOPE, version=new_version, text=target, action='save'))
    event(s, 'lead_prompt_migrated', SCOPE, from_version=version, to_version=new_version,
          from_md5=state['md5'], to_md5=state['target_md5'])
    return {**state, 'status': 'migrated', 'version': new_version, 'applied': True}


class _SchemaMissing(RuntimeError):
    pass


def _require_schema(s):
    if not sa_inspect(s.get_bind()).has_table(PromptRevision.__tablename__):
        raise _SchemaMissing()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true',
                        help='apply the narrow default prompt (default: inspect only)')
    args = parser.parse_args(argv)
    try:
        if args.apply:
            with Session.begin() as s:
                _require_schema(s)
                result = apply_group_prompt(s)
        else:
            with Session() as s:
                _require_schema(s)
                result = inspect_group_prompt(s)
    except (_SchemaMissing, OperationalError, ProgrammingError):
        print('database/schema error: apply prompt_revisions schema migration first', file=sys.stderr)
        return 2
    except ValueError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if result['status'] == 'unexpected' else 0


if __name__ == '__main__':
    raise SystemExit(main())
