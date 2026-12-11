# Bazar.com Lab 2 - Replication, Caching and Consistency

## 1. Overview

Lab 1 had one front-end, one catalog and one order service. Lab 2 keeps the same REST API but makes the back-end faster and more available:

```
                     clients
                        |
                 +--------------+   in-memory LRU cache (book lookups)
                 |  front-end   |   round-robin load balancer
                 +--------------+
                  |            |
     +------------+            +-------------+
     v (round robin)                         v (round robin)
 catalog1 (PRIMARY) <--push-- writes     order1 <--orders--> order2
 catalog2 (backup)  --forward writes-->      |       |
     ^   own books.json each                 +-------+--> catalog replicas (round robin)
     |
     +---- DELETE /cache/invalidate/<id> (before every write) ----> front-end
```

* **front-end** (not replicated, port 4568): load balancer + cache, the only entry point for clients.
* **catalog1 / catalog2** (ports 4567 / 4570): replicas with their own `books.json`.
* **order1 / order2** (ports 4569 / 4571): replicas with their own `orders.json`.
* The seven books now include the three new ones (ids 5, 6, 7).

All components talk REST/JSON over HTTP (Spark Java + Gson + `java.net.http.HttpClient`), as in Lab 1. Each component is a Docker container (`docker-compose.yml`).

## 2. How it works

### Load balancing
`FrontendService.forward()` keeps one round-robin counter per back-end tier. Every request (per-request balancing) goes to the next replica; if a replica is unreachable the next one is tried, so one dead replica does not break the system. The order service balances its calls to the catalog the same way. The chosen replica is returned in the `X-Served-By` header (and `X-Cache: HIT/MISS`), which makes the balancing visible in the demo output.

### Cache (inside the front-end process)
* Only **reads** of `GET /info/<id>` (id, title, stock, price) are cached; purchases and price/stock updates always go to the back-end.
* `LruCache`: a `LinkedHashMap` in access order with a capacity limit (`CACHE_SIZE`, default 100); the least recently used book is evicted when it is full.
* Keeping it inside the front-end process means a hit costs a function call, not a REST call (the first option in the assignment).
* `POST /admin/cache?enabled=false` switches the cache off at run time; the benchmark uses this for the "without cache" numbers.

### Strong cache consistency (server push)
Before a catalog replica changes a book it calls `DELETE /cache/invalidate/<id>` on the front-end and waits for the answer; only then does it write. The invalidation is synchronous and the write is **refused (503)** if the front-end cannot be reached, so the cache can never silently keep an old value.
A subtle race: a read that started before the invalidation could finish after it and put the old value back into the cache. The cache therefore has a *generation counter*: a reader notes the generation before asking the catalog and may store its answer only if no invalidation happened in between (`putIfUnchanged`).

### Replication of the catalog (primary-backup)
* Reads can be served by any replica.
* All writes (purchase, price, stock) are executed by one replica, the **primary** (catalog1). A backup that receives a write simply forwards it to the primary and relays the answer.
* The primary, under its lock: (1) invalidates the cache, (2) applies and saves the change, (3) pushes the new record to the backup with `PUT /internal/replicate` and waits for it. The backup invalidates the cache again before it stores the record (so a read that sneaked in between cannot leave a stale entry), then saves it.
* A backup copies the full catalog from the primary when it starts (`syncFromPrimary`), so it catches up after having been down.
* A single writer orders all writes, so replicas cannot diverge and two buyers can never both get the last copy (the check-and-decrement stays atomic in one process).

### Replication of the orders
Both order replicas accept purchases. Each order gets a UUID; after saving it locally the replica pushes it to the other one (`PUT /internal/order`), which ignores duplicates. Both `orders.json` files therefore end up with the same history. The stock decrement is not duplicated because it happens once, in the catalog primary.

## 3. Results (full tables and charts in `performance.md`)

| | no cache | cache |
|---|---|---|
| query avg | 5.15 ms | 1.07 ms (4.8x faster) |
| buy avg | 27.70 ms | 24.85 ms (noise; writes do not use the cache) |

A cache hit costs 1.19 ms; the first read after an invalidation costs 2.80 ms (the catalog round-trip). The consistency tests (buy, price update, update sent to the backup replica, replica equality) all pass.

## 4. Design trade-offs

| Decision | Why | Cost |
|---|---|---|
| Cache inside the front-end | fastest hit, no extra service | cache is lost on restart; front-end memory limits size |
| Synchronous invalidate-before-write | strong consistency (the lab's requirement) | every write waits for one or two extra HTTP calls; writes fail if the front-end is down |
| Primary-backup instead of peer-to-peer writes | simple, no conflicts, atomic purchases | the primary is a bottleneck and a single point of failure for writes |
| Round-robin per request | trivial, even load with identical replicas | ignores real load; no stickiness |
| Replicate by pushing the whole new book record | idempotent, easy to reason about | extra network traffic per write |
| Synchronous replication to the backup | backup is never behind a reply the client has seen | a slow backup slows every write |

## 5. Possible improvements

* **Primary fail-over**: elect a new primary (e.g. the backup with a heartbeat, or Raft) when catalog1 dies; currently writes stop until it returns.
* **Backup being down during a write**: keep a log of missed writes and replay it, rather than relying on the full copy at start-up.
* **Least-loaded balancing** using the number of in-flight requests per replica.
* **Cache extras**: also cache searches (invalidate by topic), a TTL as a safety net, a separate cache service shared by several front-ends, and a replicated front-end (this would require the invalidation to be broadcast to all front-ends).
* **Batching/async replication** for higher write throughput if weaker consistency were acceptable.

## 6. How to run

With Docker (needs Docker Desktop running):

```
docker compose up --build
```
Front-end: http://localhost:4568 (GUI at `/`). Catalog replicas: 4567 (primary) and 4570; order replicas: 4569 and 4571.

Without Docker (JDK 25 and Maven):

```
mvn clean package -DskipTests
bash tests/run-local.sh start
java tests/Benchmark.java http://localhost:4568 http://localhost:4570 docs/lab2 300
bash tests/run-local.sh stop
```

Useful requests: `curl -i localhost:4568/info/5` (look at `X-Cache` / `X-Served-By`), `curl -X POST localhost:4568/purchase/5`, `curl localhost:4568/admin/cache` (hit/miss/invalidation counters).

Output of a run is in `docs/lab2/lab2-client-output.txt` and `docs/lab2/server-log-*.txt`; the measurements are in `docs/lab2/performance.md` with the charts `perf-response-time.svg` and `perf-invalidation.svg`.
