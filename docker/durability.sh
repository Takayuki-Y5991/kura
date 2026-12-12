#!/usr/bin/env bash
# Restart and backup/restore on the dev transactor, run from anywhere in kura/:
#   docker/durability.sh
# Starts the transactor first with `up -d --build`, so a changed Dockerfile or compose file is
# applied (`compose restart` alone would keep the old container).
# Records the demo's story in a new database, then checks the same answers (1) after
# `docker compose restart` and (2) after backup-db, emptying the storage volume, and restore-db
# into a new database name. Step 2 deletes every database on the transactor (volume kura_kura-datomic-data).
set -euo pipefail
cd "$(dirname "$0")/.."
compose=(docker compose -f docker/compose.yaml)
# a tenant's database is its store's prefix and its name; the scripts use the tenant "default"
name="kura-durability-$(date +%s)"
restored="$name-restored"
uri() { echo "datomic:dev://localhost:4334/$1?password=kura-dev"; }
out=$(mktemp -d)
run() { clojure -M:pro:dev docker/durability.clj "$@"; }
wait_started() { # the transactor logs "System started" once it takes connections, after each start
  local since; since=$(docker inspect -f '{{.State.StartedAt}}' kura-transactor)
  for _ in $(seq 60); do docker logs --since "$since" kura-transactor 2>&1 | grep -q "System started" && return; sleep 2; done
  echo "transactor did not start" >&2; exit 1
}

"${compose[@]}" up -d --build
wait_started
run record "$name-" "$out/answers.edn"

echo "== restart"
"${compose[@]}" restart
wait_started
run check "$name-" "$out/answers.edn"

echo "== backup, empty the storage, restore"
docker exec kura-transactor bin/datomic backup-db "$(uri "$name-default")" "file:/backup/$name"
"${compose[@]}" down
docker volume rm kura_kura-datomic-data
"${compose[@]}" up -d
wait_started
docker exec kura-transactor bin/datomic restore-db "file:/backup/$name" "$(uri "$restored-default")"
run check "$restored-" "$out/answers.edn"
