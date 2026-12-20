# Bazar.com — A multi-tier online bookstore

**Distributed Operating Systems, Fall 2026**

**Lab 2 project report — Replication, caching and consistency**

## Abstract

Bazar.com started in Lab 1 as a four-book store with three Java services. Lab 2 expands the catalog to seven books and runs five service instances. The front end distributes requests across two catalog replicas and two order replicas. It caches recent reads in memory and invalidates affected entries before the catalog changes.

In three benchmark rounds, caching reduced mean query time from **3.473 ms to 0.500 ms**. Mean purchase time increased from **41.912 ms to 49.221 ms**. When 20 clients competed for five copies, exactly five purchases succeeded and both catalog replicas ended with zero stock.

## 1. System design

The services use Spark Java to expose HTTP endpoints and exchange JSON. Clients use a single front end. Each back-end process owns a separate persistent JSON file.

| Component | Instances | Responsibility |
|---|---:|---|
| Front end | 1 | Serves the website, checks the cache and selects a replica using round robin. |
| Catalog | 2 | Stores titles, topics, prices and stock. Handles searches, book details and inventory changes. |
| Order | 2 | Processes purchases, coordinates stock changes with the catalog and records orders. |

```mermaid
flowchart TD
    U[Browser or REST client] --> F[Front end]
    F --> Q{Request type}
    Q -->|Read| H{Cache hit?}
    H -->|Yes| R[Return cached result]
    H -->|No| C[Select a catalog replica]
    Q -->|Purchase| O[Select an order replica]
    O --> W[Catalog write coordinator]
    Q -->|Price or stock update| W
    W --> I[Invalidate affected cache entries]
    I -->|After acknowledgment| R2[Update and replicate stock]
    C -->|Successful lookup| S[Cache and return result]
```

The front end alternates between catalog replicas for reads that miss the cache. It maintains a separate rotation for orders. A cache hit avoids a back-end request. Purchases and price or stock updates always reach the responsible service.

### Replication and recovery

Each replica pair has one fixed write coordinator. A follower forwards writes to the coordinator so that concurrent updates follow a single order. In `ReplicaStore.java`, the coordinator saves a complete JSON snapshot locally and sends it to the follower with an increasing sequence number. The follower rejects older snapshots and returns a SHA-256 digest of the installed data. The coordinator confirms replication when the request succeeds and the digests match.

Before serving a read, a follower compares its local digest with the coordinator’s confirmed digest. If it cannot verify the data, it rejects the read. A background task checks the peer again one second after each check finishes and resends the snapshot when necessary.

### Cache consistency

The front end uses an in-memory cache with least recently used (LRU) eviction. Eviction manages capacity. Server-push invalidation keeps cached results current when a purchase, restock or price update changes a book.

1. The catalog asks the front end to invalidate the affected entries.
2. The front end removes those entries and activates a barrier that prevents an overlapping read from caching the old value. It then acknowledges the request.
3. The catalog writes and replicates the update after receiving acknowledgment.
4. Once the update completes, the barrier is released. The next lookup fetches the current data and can fill the cache again.

The barrier matters because a reader could otherwise fetch the old price between eviction and the database write. The overlap test confirmed that both catalog files still held the previous price at acknowledgment and that the concurrent reader received the new price.

## 2. Verification

The smoke test passed **23 of 23 checks**. Separate integration tests covered replication, concurrent purchases, cache invalidation and recovery.

| Test | Observed result |
|---|---|
| Catalog and search | All seven books were available. Searching for `distributed systems` returned books 1, 2 and 5. |
| Cache behavior | Repeated lookups produced a miss followed by a hit. Error responses stayed out of the cache. |
| Concurrent purchases | With five copies and 20 attempts, five returned `201` and 15 returned `409`. Both catalogs ended at zero. |
| Routing and order records | Each order replica received ten attempts. Both logs contained the same five new, unique orders. |
| Request replay | Reusing the same purchase key did not create another order. |
| Recovery | Tests covered failed writes, rejected invalidation, stale reads and synchronization after a replica restarted. |

See the [test results](docs/lab2/test-results.md), [client output](docs/lab2/client-output.txt) and [server logs](docs/lab2/server-logs.txt).

## 3. Performance evaluation

The benchmark ran three rounds per cache setting, totaling 300 queries and 300 successful purchases **per setting**. Replication remained enabled in both configurations. Percentage changes use the uncached mean as the baseline.

| Operation | Mean without cache | Mean with cache | Change in response time |
|---|---:|---:|---:|
| Query | 3.473 ms | 0.500 ms | 85.6% lower |
| Purchase | 41.912 ms | 49.221 ms | 17.4% higher |

Caching saved **2.973 ms per query** on average. Purchases took **7.309 ms longer** with caching enabled. Invalidation and barrier release took an average of **2.497 ms** on the measured purchase path. That timing explains only part of the observed difference. Separate timings for disk writes and replication would help identify other contributors.

### First read after invalidation

| Operation that invalidated the cache | Mean latency of the next cache miss |
|---|---:|
| Stock update | 2.122 ms |
| Price update | 1.694 ms |
| Purchase | 2.341 ms |

The first read after each change had to fetch fresh catalog data. The longest mean miss followed a purchase. These results describe the measured workload. A store with a different mix of reads and writes may see a different overall benefit.

See the [performance report and graphs](docs/performance/performance-report.md) and [raw measurements](docs/performance/benchmark-results.csv).

## 4. Running the project

Run commands from the project directory containing `pom.xml`, `docker-compose.yml` and `scripts/`. If two folders have the same project name, open the inner folder in VS Code.

### Docker Compose

Start Docker and run the following commands with the configured ports available.

```bash
docker compose up --build -d --wait
docker compose ps
```

Open [the bookstore](http://localhost:4568) with the default front-end mapping. If the mapping differs, use the published front-end port shown by `docker compose ps`. To inspect logs or stop the services, run the corresponding command below. The four data volumes survive a normal shutdown.

```bash
docker compose logs
docker compose down
```

### Windows PowerShell without Docker

Use JDK 25 and Maven. The local launcher starts all five processes. The following port assignments avoid conflicts with the original Lab 1 services.

```powershell
mvn clean package
powershell -ExecutionPolicy Bypass -File .\scripts\start-local.ps1 -FrontendPort 24668 -Catalog1Port 24667 -Catalog2Port 24670 -Order1Port 24669 -Order2Port 24671
```

Open [the local bookstore](http://127.0.0.1:24668). Catalog replicas use ports `24667` and `24670`. Order replicas use `24669` and `24671`. Local runtime data is under `data/lab2/`.

Run the tests and benchmarks with the supplied scripts.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run-tests.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\run-benchmark.ps1
```

To stop the local services, or before restarting when a launch manifest already exists, run the stop script from the same directory.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\stop-local.ps1
```

### Running replicas on separate machines

Use reachable hostnames or IP addresses for cross-machine calls. Give each replica its own `DATA_DIR` and configure its listening `PORT` and `REPLICA_ID`. For each catalog or order pair, set `REPLICA_PEER_URL` on the coordinator to the follower’s address. Set `REPLICA_PRIMARY_URL` on the follower to the coordinator’s address. Setting both URLs on the same process causes startup to fail. Use the service definitions in [docker-compose.yml](docker-compose.yml) as the reference for the remaining addresses.

## 5. REST API and demonstration

| Front-end request | Result or request body |
|---|---|
| `GET /` | Bookstore web page |
| `GET /catalog/books` | All books |
| `GET /search/<topic>` | Matching book IDs and titles |
| `GET /search?topic=<topic>` | Full records for the matching books |
| `GET /info/<id>` | Title, topic, price and available quantity |
| `POST /purchase/<id>` | `201` for a new order, `404` for an unknown book or `409` for exhausted stock |
| `PUT /catalog/books/<id>/price` | Send `{"price":12.5}` to set the price. |
| `PUT /catalog/books/<id>/stock` | Send `{"stock":10}` to set stock or `{"delta":5}` to add five copies. |

The catalog also accepts `POST /catalog/books/<id>/purchase` for stock changes. The order service exposes `GET /orders` for inspecting its order log.

The following example uses the default Docker front-end port. For the local PowerShell configuration, use port `24668` instead. **The purchase records an order and consumes one available copy.** Use test data for this demonstration.

```bash
curl "http://localhost:4568/search/distributed%20systems"
curl http://localhost:4568/info/2
curl http://localhost:4568/info/2
curl -X POST http://localhost:4568/purchase/2
curl http://localhost:4568/info/2
```

With a cold cache, the first lookup of book 2 should miss and the second should hit. After a successful purchase, the next lookup should miss and show one fewer copy. Check the logs to distinguish a cache hit from a back-end read.

## 6. Limitations and future work

A fixed coordinator simplifies write ordering but limits availability during an outage. A `503` after a local save can leave a purchase pending. A client retry should reuse the original request key to avoid creating a second order.

Full snapshots keep recovery simple for a small catalog. As the order log grows, transmitting only new records between periodic snapshots would reduce network traffic. A useful follow-up experiment would vary the proportion of purchases and measure the 95th-percentile response time as well as the mean.

Further details are in the [design document](docs/lab2/design.md) and [architecture notes](docs/lab2/architecture.md).
