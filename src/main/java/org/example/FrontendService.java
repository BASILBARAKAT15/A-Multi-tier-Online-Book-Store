package org.example;

import static spark.Spark.*;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Front-end microservice (default port 4568). NOT replicated.
 *
 * The only service clients talk to. It validates requests and forwards
 * them over HTTP: search/info go to a catalog replica, purchase goes to an
 * order replica. It also serves the bookstore web page.
 *
 * Lab 2 additions:
 *  - Load balancing: CATALOG_URL and ORDER_URL may list several replicas
 *    (comma-separated). Every request goes to the next replica in
 *    round-robin order; if a replica is unreachable the next one is tried.
 *  - In-memory LRU cache of book lookups (GET /info/:id). A lookup is
 *    answered from the cache when possible; writes (price / stock updates
 *    and purchases) always go to the back-end and never touch the cache.
 *  - Cache consistency: before a catalog replica changes a book it calls
 *    DELETE /cache/invalidate/:id (server push), which removes the entry.
 */
public class FrontendService {

    // HTTP client used for all calls to the back-end services.
    private static final HttpClient client = HttpClient.newHttpClient();

    // Back-end replica addresses come from the environment (comma-separated)
    // so the tiers can run on different machines.
    private static final List<String> CATALOG_URLS = splitUrls(
            System.getenv().getOrDefault("CATALOG_URL", "http://localhost:4567"));

    private static final List<String> ORDER_URLS = splitUrls(
            System.getenv().getOrDefault("ORDER_URL", "http://localhost:4569"));

    private static final int PORT = Integer.parseInt(
            System.getenv().getOrDefault("PORT", "4568"));

    // Round-robin positions for the load balancer.
    private static final AtomicInteger nextCatalog = new AtomicInteger();
    private static final AtomicInteger nextOrder = new AtomicInteger();

    // Cache settings: CACHE_SIZE = max number of books kept,
    // CACHE_ENABLED can be switched at run time (used by the benchmarks).
    private static final LruCache cache = new LruCache(Integer.parseInt(
            System.getenv().getOrDefault("CACHE_SIZE", "100")));

    private static volatile boolean cacheEnabled = Boolean.parseBoolean(
            System.getenv().getOrDefault("CACHE_ENABLED", "true"));

    /** A reply from a back-end replica plus which replica produced it. */
    private record Reply(int status, String body, String servedBy) {}

    public static void main(String[] args) {

        port(PORT);

        // Allow the browser to call the API routes.
        before((req, res) -> {
            res.header("Access-Control-Allow-Origin", "*");
            res.header("Access-Control-Allow-Methods",
                    "GET,POST,PUT,DELETE,OPTIONS");
            res.header("Access-Control-Allow-Headers", "Content-Type");
        });

        options("/*", (req, res) -> "");

        // Serve the bookstore GUI.
        get("/", (req, res) -> {
            Path index = Path.of("src", "main", "resources", "public", "index.html");

            if (!Files.exists(index)) {
                res.status(404);
                return "index.html not found: " + index.toAbsolutePath();
            }

            res.type("text/html; charset=utf-8");
            return Files.readString(index);
        });

        // List all books (not cached: it contains stock of every book).
        get("/catalog/books", (req, res) ->
                relay(forward(CATALOG_URLS, nextCatalog, "GET",
                        "/catalog/books", null), res, "-"));

        // Search books by topic.
        get("/search", (req, res) -> {
            String topic = req.queryParams("topic");

            if (topic == null || topic.isBlank()) {
                res.status(400);
                res.type("application/json");
                return "{\"error\":\"Please provide a topic\"}";
            }

            String encodedTopic = URLEncoder.encode(
                    topic, StandardCharsets.UTF_8);

            return relay(forward(CATALOG_URLS, nextCatalog, "GET",
                    "/catalog/search?topic=" + encodedTopic, null), res, "-");
        });

        // Appendix-style search: GET /search/<topic>.
        get("/search/:topic", (req, res) -> {
            String encoded = URLEncoder.encode(
                    req.params(":topic"), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return relay(forward(CATALOG_URLS, nextCatalog, "GET",
                    "/search/" + encoded, null), res, "-");
        });

        // Get information about one book: served from the cache if possible.
        get("/info/:id", (req, res) -> {
            String id = req.params(":id");

            if (!id.matches("\\d+")) {
                res.status(400);
                res.type("application/json");
                return "{\"error\":\"Invalid book ID\"}";
            }

            String key = "info:" + Integer.parseInt(id);

            if (cacheEnabled) {
                String cached = cache.get(key);

                if (cached != null) {
                    System.out.println("[frontend] GET /info/" + id
                            + " -> 200 (cache HIT) " + cached);
                    res.header("X-Cache", "HIT");
                    res.header("X-Served-By", "cache");
                    res.type("application/json");
                    return cached;
                }
            }

            // Note the cache generation BEFORE asking the catalog, so an
            // invalidation that arrives meanwhile prevents storing the
            // (possibly stale) answer.
            long generation = cache.generation();

            Reply reply = forward(CATALOG_URLS, nextCatalog, "GET",
                    "/info/" + id, null);

            if (cacheEnabled && reply.status() == 200) {
                cache.putIfUnchanged(key, reply.body(), generation);
            }

            return relay(reply, res, cacheEnabled ? "MISS" : "OFF");
        });

        // Update book price (write: goes to the back-end, never the cache).
        put("/catalog/books/:id/price", (req, res) ->
                relay(forward(CATALOG_URLS, nextCatalog, "PUT",
                        "/catalog/books/" + req.params(":id") + "/price",
                        req.body()), res, "-"));

        // Update book stock (write).
        put("/catalog/books/:id/stock", (req, res) ->
                relay(forward(CATALOG_URLS, nextCatalog, "PUT",
                        "/catalog/books/" + req.params(":id") + "/stock",
                        req.body()), res, "-"));

        // Purchase a book through an Order replica (write).
        post("/purchase/:id", (req, res) -> {
            String id = req.params(":id");

            if (!id.matches("\\d+")) {
                res.status(400);
                res.type("application/json");
                return "{\"error\":\"Invalid book ID\"}";
            }

            return relay(forward(ORDER_URLS, nextOrder, "POST",
                    "/purchase/" + id, null), res, "-");
        });

        // ---- cache management ----

        // Server-push invalidation, called by a catalog replica BEFORE it
        // changes a book. Replies only after the entry is gone.
        delete("/cache/invalidate/:id", (req, res) -> {
            String id = req.params(":id");

            if (!id.matches("\\d+")) {
                res.status(400);
                return "{\"error\":\"Invalid book ID\"}";
            }

            boolean removed = cache.invalidate("info:" + Integer.parseInt(id));
            System.out.println("[cache] invalidate book " + id
                    + (removed ? " (entry removed)" : " (was not cached)"));

            res.type("application/json");
            return "{\"invalidated\":" + id + ",\"wasCached\":" + removed + "}";
        });

        // Cache statistics: GET /admin/cache
        get("/admin/cache", (req, res) -> {
            res.type("application/json");
            return "{\"enabled\":" + cacheEnabled + ",\"stats\":"
                    + cache.stats() + "}";
        });

        // Switch the cache on/off: POST /admin/cache?enabled=false
        post("/admin/cache", (req, res) -> {
            cacheEnabled = Boolean.parseBoolean(req.queryParams("enabled"));
            System.out.println("[cache] enabled = " + cacheEnabled);
            res.type("application/json");
            return "{\"enabled\":" + cacheEnabled + "}";
        });

        // Empty the cache and reset the counters: DELETE /admin/cache
        delete("/admin/cache", (req, res) -> {
            cache.clear();
            res.type("application/json");
            return "{\"cleared\":true}";
        });

        System.out.println("Frontend Service is running on port " + PORT
                + " | catalog replicas: " + CATALOG_URLS
                + " | order replicas: " + ORDER_URLS
                + " | cache: " + (cacheEnabled ? "on" : "off"));
    }

    private static List<String> splitUrls(String csv) {
        List<String> urls = new ArrayList<>();
        for (String part : csv.split(",")) {
            if (!part.isBlank()) {
                urls.add(part.trim());
            }
        }
        return urls;
    }

    /**
     * Load balancer: sends the request to the next replica (round-robin).
     * If that replica cannot be reached, the following ones are tried.
     */
    private static Reply forward(List<String> replicas, AtomicInteger counter,
                                 String method, String path, String body)
            throws Exception {

        int start = Math.floorMod(counter.getAndIncrement(), replicas.size());
        Exception last = null;

        for (int i = 0; i < replicas.size(); i++) {
            String base = replicas.get((start + i) % replicas.size());

            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(URI.create(base + path));

                if (body != null) {
                    builder.header("Content-Type", "application/json");
                }

                builder.method(method, body == null || body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));

                HttpResponse<String> result = client.send(
                        builder.build(), HttpResponse.BodyHandlers.ofString());

                System.out.println("[frontend] " + method + " " + path
                        + " -> " + base + " " + result.statusCode()
                        + " " + result.body());

                return new Reply(result.statusCode(), result.body(), base);
            } catch (java.io.IOException e) {
                last = e;
                System.err.println("[frontend] replica " + base
                        + " unreachable: " + e.getMessage());
            }
        }

        throw last;
    }

    /** Copies a back-end reply into the client response. */
    private static String relay(Reply reply, spark.Response res, String cacheState) {
        res.type("application/json");
        res.status(reply.status());
        res.header("X-Served-By", reply.servedBy());
        res.header("X-Cache", cacheState);
        return reply.body();
    }
}
