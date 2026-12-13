#!/bin/bash
set -eu
umask 077
volume=$(docker volume inspect tower-huoke_secrets --format '{{.Mountpoint}}')
out=$(mktemp "$volume/.channels.XXXXXX")
trap 'rm -f "$out"' EXIT
docker exec cpr-postgres psql -X -v ON_ERROR_STOP=1 -U codex_proxy -d new_api -Atc "
SELECT COALESCE(json_agg(c ORDER BY c.id), '[]') FROM (
  SELECT id, name, ARRAY(SELECT DISTINCT trim(m) FROM unnest(string_to_array(models, ',')) m
                         WHERE trim(m) <> '' ORDER BY trim(m)) AS models
  FROM channels WHERE status = 1 AND models IS NOT NULL AND trim(models) <> ''
) c" > "$out"
python3 -c 'import json,sys; assert isinstance(json.load(open(sys.argv[1])),list)' "$out"
chown 10001:10001 "$out"
mv -f "$out" "$volume/newapi-channels.json"
