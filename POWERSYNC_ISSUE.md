# [MySQL] from 1.25.0: write checkpoint never reaches an open sync stream on an idle source

## Summary

If there is inactivity on a write (more than 45s), open sync streams stop syncing. This seems to have been introduced in 1.25.0.

Steps to repro (in UI) - see https://github.com/ckritzinger/mysql_kotlin_pos_example/compare/powersync-android...mysql-checkpoint-issue?expand=1 for details

1. Open the app online, on the Register screen. Keep any other terminal apps and the back office idle, because any MySQL write during step 3 hides the bug.
2. Tap Latte, then Charge $4.50. The sale shows up in Recent sales and uploads.
3. Don't touch anything for 45 s.
4. Change a price from the CLI:
docker compose exec -T mysql mysql -uroot -ppos pos -e "UPDATE products SET price = 9.99 WHERE sku='ESP'"
5. Note the issue: the Espresso button stays at $3.00. Wait as long as you like, or change more prices; nothing updates. There's no status line or error either, because the app thinks it's online and up to date.
6. Unfreeze: force-stop the app and relaunch it, or toggle airplane mode. Espresso now shows $9.99.

## Workaround

A MySQL event that writes a row every 5 s, so the binlog never sits idle for 30 s:

```sql
CREATE TABLE pos.powersync_heartbeat (id INT PRIMARY KEY, beat DATETIME(3) NOT NULL);
INSERT INTO pos.powersync_heartbeat VALUES (1, UTC_TIMESTAMP(3));
CREATE EVENT pos.powersync_heartbeat ON SCHEDULE EVERY 5 SECOND
  DO UPDATE pos.powersync_heartbeat SET beat = UTC_TIMESTAMP(3) WHERE id = 1;
```

## Details

Since 1.25.0, with a MySQL source, if a client requests a write checkpoint and MySQL then stays idle for 30 s, the client's open sync stream never announces that write checkpoint. The client holds its local write lock and doesn't apply any downloaded data until it reconnects. Later changes in MySQL don't fix it.

- **Regression:** 1.24.0 works and 1.25.0 freezes. I bisected this with a headless repro (below). The first release with the bug is also the first release with #706 (`41dcd7a4`, "[MySQL] Fix idle keepalive LSN stall and multi-server-UUID GTID parsing").
- **Underlying gap:** `MySQLRouteAPIAdapter.createReplicationHead` ignores `shouldAdvance` (`// TODO: make sure another message is replicated when shouldAdvance is true`, there since #201 in Feb 2025). The Postgres, MSSQL, MongoDB and Convex adapters all force a new source marker at that point. Before 1.25.0 the missing marker happened not to matter. #706 made the write checkpoint's head LSN and the idle keepalive LSN identical, so the gap now causes a freeze.

## Environment

- MySQL 8.4 with GTID mode and MongoDB 7.0 bucket storage (single-node replica set), using the default managed write checkpoints.
- Code references are from `origin/main` at `c47945b`, which is the latest commit at the time of writing.

## Versions tested (headless repro, 45 s idle, heartbeat workaround off)

| Version | Result | Write checkpoint `lsns.1` | `processed_at_lsn` |
|---|---|---|---|
| 1.20.0 | OK | `…20\|<uuid>:1-20\|mysql-bin.000003\|1158` | `…20\|<uuid>:20\|mysql-bin.000003\|824` |
| 1.24.0 | OK (×2) | `…20\|<uuid>:1-20\|…\|1158` | `…20\|<uuid>:20\|…\|824` |
| **1.25.0** | **froze** | `…20\|<uuid>:20\|…\|1158` | `…20\|<uuid>:20\|…\|1158` |
| 1.28.0 | froze | same as 1.25.0 | same as 1.25.0 |
| 1.29.1 | froze | same as 1.25.0 | same as 1.25.0 |
| 1.29.1, 5 s idle | OK (positive control) | `…20\|…\|1158` | `…21\|…\|1579` (stamped by the next real write) |

On 1.24.0, the stream announced the write checkpoint on its own about 30 s after the request, before any other MySQL write. The service log shows `Updated checkpoint: 9 | write: 1 | updated: []`.

We also see the freeze from a real Android client (`com.powersync:core` 1.16.1) on 1.28.3 (2/2) and 1.29.1 (3/3 and more).

## What happens on 1.25.0+

1. The client uploads a write, and the backend commits it to MySQL at GTID position **N**.
2. The Service replicates N, and the client's open stream gets a checkpoint whose `lsn` is N.
3. The client requests a write checkpoint. `createReplicationHead` reads the head, which is N, and storage saves `lsns.1 = N` and `processed_at_lsn = null`, then returns `shouldAdvance: true`. The MySQL adapter ignores that, so nothing new is written to the binlog.
4. After 30 s idle, the binlog heartbeat leads to a keepalive commit at **N**. Since #706 this LSN is the commit position of the last transaction, so it is exactly equal to the head from step 3. The commit stamps `processed_at_lsn = N` ([`MongoBucketBatchV3.ts:1024-1028`](https://github.com/powersync-ja/powersync-service/blob/c47945bf2f1c36e8455825ba431c4fd3422c9c8b/modules/module-mongodb-storage/src/storage/implementation/v3/MongoBucketBatchV3.ts#L1024-L1028)).
5. The open stream only picks up write checkpoints with `processed_at_lsn > lastCheckpoint.lsn AND <= nextCheckpoint.lsn` ([`MongoWriteCheckpointAPI.ts:283`](https://github.com/powersync-ja/powersync-service/blob/c47945bf2f1c36e8455825ba431c4fd3422c9c8b/modules/module-mongodb-storage/src/storage/implementation/MongoWriteCheckpointAPI.ts#L283)). `N > N` is false, so the stream misses it.
6. Later commits don't help. `processed_at_lsn` is no longer null, so they don't update it, and it stays at N, below every later window. The stream keeps announcing the previous `write_checkpoint`.
7. A reconnect fixes it, because stream start uses `lastManagedWriteCheckpoint` (`'lsns.1': { $lte: lsn }`).

If another MySQL write lands within 30 s of step 3, that commit stamps the write checkpoint at a newer LSN and the stream sees it. That's why busy sources hide the bug. A quiet source (a small shop, dev or staging) hits it on most uploads.

**Why 1.24.0 worked:** the head used the full `Executed_Gtid_Set` (`<uuid>:1-20`), and the keepalive used the start-of-transaction offset (`…|824`). Those strings happened to sort so that the keepalive stamp landed inside the stream's next window. This worked by luck of string ordering rather than by design. #706 rightly made the head and keepalive LSNs consistent, and that removed the accident.

## Code

- [`MySQLRouteAPIAdapter.ts:286-291`](https://github.com/powersync-ja/powersync-service/blob/c47945bf2f1c36e8455825ba431c4fd3422c9c8b/modules/module-mysql/src/api/MySQLRouteAPIAdapter.ts#L286-L291)
  ```ts
  async createReplicationHead<T>(callback: api.ReplicationHeadCallback<T>): Promise<T> {
    const head = await this.getReplicationHead();
    // TODO: make sure another message is replicated when shouldAdvance is true
    const { response } = await callback(head);
    return response;
  }
  ```
- How other sources handle it:
  - Postgres runs `pg_logical_emit_message` ([`PostgresRouteAPIAdapter.ts:249-263`](https://github.com/powersync-ja/powersync-service/blob/c47945bf2f1c36e8455825ba431c4fd3422c9c8b/modules/module-postgres/src/api/PostgresRouteAPIAdapter.ts#L249-L263)).
  - MSSQL runs a `MERGE` into its checkpoints table ([`MSSQLRouteAPIAdapter.ts:24-34`](https://github.com/powersync-ja/powersync-service/blob/c47945bf2f1c36e8455825ba431c4fd3422c9c8b/modules/module-mssql/src/api/MSSQLRouteAPIAdapter.ts#L24-L34)).
  - MongoDB and Convex do the same in their own checkpoint implementations.
- Both `/write-checkpoint2.json` and `/sync/checkpoint-request` go through `createWriteCheckpoint` → `createReplicationHead`, so I'd expect `checkpointMode: 'requests'` to be affected too. I've read the code for this but haven't tested it.

## Reproduction (headless, no client SDK)

1. Start a MySQL source and MongoDB storage.
2. Open a sync stream with curl (`POST /sync/stream`) and wait for `checkpoint_complete`.
3. `UPDATE` one synced row, then wait 5 s so it is replicated.
4. `GET /write-checkpoint2.json` returns `write_checkpoint: 1`.
5. Leave MySQL idle for 45 s.
6. `UPDATE` another synced row.
7. Result: the new row data arrives on the stream, but every checkpoint still says `write: null` and `write_checkpoint` 1 is never announced. The document has `processed_at_lsn == lsns.1`.

The script I used is attached (`powersync-issue-repro.sh [tag] [idle_s]`, where the tag defaults to 1.29.1). It wraps a small docker-compose stack and prints OK or FROZE plus the `write_checkpoints` document.

## Possible fixes

1. **Implement the TODO the way MSSQL does.** On `shouldAdvance`, write to a small PowerSync-owned table so MySQL creates a new GTID. Catch: the documented MySQL privileges are `REPLICATION SLAVE`, `REPLICATION CLIENT` and `SELECT` only, so this needs a write grant on one table and a docs change. MySQL has no equivalent of `pg_logical_emit_message`, and empty transactions don't create a GTID.
2. **Fix it in storage.** Make sure a keepalive at an LSN the stream has already reached can't stamp a write checkpoint into a window that's already closed. For example, leave `processed_at_lsn` null when `lsn == last_checkpoint_lsn` and let the next commit that moves the LSN forward stamp it. That restores the pre-1.25 behaviour without a source write, but the write checkpoint then waits for the next real write. It's only a stopgap; option 1 is the real fix.

Reverting #706 isn't a good option, since it fixed a real stall (#704).

## Possibly related: #846

#846 has the same symptom: the stream keeps announcing the previous `write_checkpoint`, `processed_at_lsn` ends up at or below `lastCheckpoint.lsn`, and a reconnect fixes it. But it's on a **Postgres** source, and Postgres does emit a marker on `shouldAdvance`, so the trigger above doesn't apply there as described. It may be a different way into the same storage state, so a storage-side guard (fix 2) could be relevant to both.

---

AI disclosure: the investigation, bisect and this write-up were produced with Claude (Claude Code), and reviewed by me. Issue repro-ed manually via both UI.
