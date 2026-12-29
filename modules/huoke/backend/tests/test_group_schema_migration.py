"""Guards for the additive group settlement schema and its SQL migration."""
import sqlite3
from pathlib import Path

from app import group_ingest, group_inbox  # noqa: F401 - register ORM tables
from app.db import Base


ROOT = Path(__file__).resolve().parents[4]
MIGRATION = ROOT / 'deploy' / 'huoke-group-schema-v1.sql'
DOWN = ROOT / 'deploy' / 'huoke-group-schema-v1-down.sql'
TABLES = (
    'group_collector_checkpoints',
    'group_gaps',
    'group_notifications',
    'group_switches',
    'prompt_revisions',
    'group_device_credentials',
)


def test_group_schema_migration_is_idempotent_and_matches_orm_columns():
    sql = MIGRATION.read_text(encoding='utf-8')
    with sqlite3.connect(':memory:') as db:
        db.executescript(sql)
        db.executescript(sql)
        actual_tables = {row[0] for row in db.execute(
            "select name from sqlite_master where type='table'")}
        assert set(TABLES) <= actual_tables
        for name in TABLES:
            expected = {column.name for column in Base.metadata.tables[name].columns}
            actual = {row[1] for row in db.execute(f'pragma table_info("{name}")')}
            assert actual == expected, name
            expected_indexes = {index.name for index in Base.metadata.tables[name].indexes}
            actual_indexes = {row[0] for row in db.execute(
                "select name from sqlite_master where type='index' and tbl_name=?", (name,))}
            assert expected_indexes <= actual_indexes, name


def test_guarded_down_migration_covers_every_new_table():
    sql = DOWN.read_text(encoding='utf-8')
    assert 'refusing to drop non-empty table' in sql
    for name in TABLES:
        assert f"'{name}'" in sql
        assert f'DROP TABLE IF EXISTS {name};' in sql
