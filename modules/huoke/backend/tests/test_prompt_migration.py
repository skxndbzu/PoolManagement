"""Tests for the guarded production group-prompt migration."""
import hashlib
import pytest
from sqlalchemy import create_engine, select
from sqlalchemy.orm import sessionmaker

from app import prompt_migration
from app.db import Base, PromptRevision, Session, SourcePolicy
from app.lead_prompts import current_prompt
from app.prompt_migration import apply_group_prompt, inspect_group_prompt

TARGET = 'narrow target prompt for tests'
LEGACY = 'legacy broad production prompt for tests'
LEGACY_MD5 = hashlib.md5(LEGACY.encode()).hexdigest()


def _legacy_row():
    with Session.begin() as s:
        s.add(SourcePolicy(channel='prompt:groups', enabled=True,
                           options={'text': LEGACY}, version=6))


def test_prompt_migration_detects_legacy_then_applies_and_preserves_history():
    _legacy_row()
    with Session() as s:
        state = inspect_group_prompt(s, legacy_md5=LEGACY_MD5, target_text=TARGET)
        assert state['status'] == 'migration_required'
        assert state['version'] == 6 and state['md5'] == LEGACY_MD5
    with Session.begin() as s:
        result = apply_group_prompt(s, legacy_md5=LEGACY_MD5, target_text=TARGET)
        assert result['status'] == 'migrated' and result['applied'] is True
    with Session() as s:
        text, version = current_prompt(s, 'groups')
        assert version == 7 and text == TARGET
        rows = list(s.scalars(select(PromptRevision).where(
            PromptRevision.scope == 'groups').order_by(PromptRevision.version)))
        assert [(row.version, row.action, row.text) for row in rows] == [
            (6, 'snapshot', LEGACY), (7, 'save', TARGET),
        ]
    with Session.begin() as s:
        again = apply_group_prompt(s, legacy_md5=LEGACY_MD5, target_text=TARGET)
        assert again['status'] == 'already_target' and again['applied'] is False
    with Session() as s:
        assert len(list(s.scalars(select(PromptRevision).where(
            PromptRevision.scope == 'groups')))) == 2


def test_prompt_migration_refuses_conflicting_history_snapshot():
    _legacy_row()
    with Session.begin() as s:
        s.add(PromptRevision(scope='groups', version=6, text='different snapshot',
                             action='snapshot'))
    with Session.begin() as s:
        with pytest.raises(ValueError, match='snapshot conflicts'):
            apply_group_prompt(s, legacy_md5=LEGACY_MD5, target_text=TARGET)
    with Session() as s:
        row = s.get(SourcePolicy, 'prompt:groups')
        assert row.version == 6 and row.options['text'] == LEGACY


def test_prompt_migration_cli_requires_prompt_revisions_schema(tmp_path, monkeypatch, capsys):
    engine = create_engine('sqlite:///' + str(tmp_path / 'missing-schema.sqlite'))
    Base.metadata.create_all(engine, tables=[SourcePolicy.__table__])
    monkeypatch.setattr(prompt_migration, 'Session', sessionmaker(engine))
    assert prompt_migration.main([]) == 2
    assert 'prompt_revisions' in capsys.readouterr().err
    assert prompt_migration.main(['--apply']) == 2


def test_prompt_migration_refuses_unexpected_prompt_without_changing_it():
    with Session.begin() as s:
        s.add(SourcePolicy(channel='prompt:groups', enabled=True,
                           options={'text': 'owner custom prompt'}, version=6))
    with Session.begin() as s:
        with pytest.raises(ValueError, match='expected legacy'):
            apply_group_prompt(s, legacy_md5=LEGACY_MD5, target_text=TARGET)
    with Session() as s:
        row = s.get(SourcePolicy, 'prompt:groups')
        assert row.version == 6 and row.options['text'] == 'owner custom prompt'
        assert list(s.scalars(select(PromptRevision).where(
            PromptRevision.scope == 'groups'))) == []
