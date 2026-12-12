package org.example;

import static spark.Spark.*;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Catalog microservice (back-end tier, default port 4567).
 *
 * Owns the book catalog: title, topic, price and stock of each book.
 * Supports queries (by topic or by item number) and updates (price,
 * stock), plus an atomic "purchase one copy" operation used by the
 * order service. State is kept in memory and saved to data/books.json
 * after every change, so it survives restarts.
 *
 * Lab 2 - replication (primary-backup): the catalog runs as two replicas,
 * each with its own copy of books.json. Reads are answered by whichever
 * replica the front-end picked. All writes are executed by ONE replica,
 * the primary (the one started without PRIMARY_URL); a backup forwards
 * any write it receives to the primary. For every write the primary
 *   1. tells the front-end cache to invalidate the book (BEFORE writing),
 *   2. applies and saves the change,
 *   3. pushes the new book record to the backup(s) (/internal/replicate),
 *      which invalidate the cache again before applying it.
 * Because a single replica orders all writes, two buyers can never both
 * get the last copy, and the replicas never diverge.
 */
public class CatalogService {

    // Converts objects to/from JSON for the REST replies and the data file.
    private static final Gson gson = new Gson();

    // Port and data directory can be overridden with environment variables
    // so the service can run on any machine or container.
    private static final int PORT = Integer.parseInt(
            System.getenv().getOrDefault("PORT", "4567"));

    private static final Path DATA_FILE = Path.of(
            System.getenv().getOrDefault("DATA_DIR", "data"), "books.json");

    // --- Replication settings (all optional; empty = single catalog) ---

    // Address of the primary replica. Empty means "this replica IS the primary".
    private static final String PRIMARY_URL =
            System.getenv().getOrDefault("PRIMARY_URL", "").trim();

    // Comma-separated addresses of the other replicas the primary pushes writes to.
    private static final List<String> PEER_URLS = splitUrls(
            System.getenv().getOrDefault("PEER_URLS", ""));

    // Front-end whose cache must be invalidated before a book changes.
    private static final String FRONTEND_URL =
            System.getenv().getOrDefault("FRONTEND_URL", "").trim();

    private static final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();

    // One lock protects the catalog: Spark handles each request on its own
    // thread, so every read or change of "books" happens inside it.
    private static final Object lock = new Object();
    private static final List<Book> books = new ArrayList<>();

    public static void main(String[] args) {

        loadBooks();
        port(PORT);

        // Check that the service is running.
        get("/", (req, res) ->
                "Catalog Service is running on port " + PORT);

        // Return all books.
        get("/catalog/books", (req, res) -> {
            res.type("application/json");

            synchronized (lock) {
                return gson.toJson(books);
            }
        });

        // query-by-subject (query-string style): GET /catalog/search?topic=...
        // Returns the full record of every book on that topic.
        get("/catalog/search", (req, res) -> {
            String topic = req.queryParams("topic");

            if (topic == null || topic.isBlank()) {
                return error(res, 400, "Please provide a topic");
            }

            List<Book> result = new ArrayList<>();

            synchronized (lock) {
                for (Book book : books) {
                    if (book.topic.equalsIgnoreCase(topic)) {
                        result.add(book);
                    }
                }
            }

            logSearch(topic, result);

            res.type("application/json");
            return gson.toJson(result);
        });

        // Appendix-style search: GET /search/<topic> returns [{id, title}].
        get("/search/:topic", (req, res) -> {
            String topic = req.params(":topic");
            List<Map<String, Object>> result = new ArrayList<>();
            List<Book> matches = new ArrayList<>();

            synchronized (lock) {
                for (Book book : books) {
                    if (book.topic.equalsIgnoreCase(topic)) {
                        matches.add(book);

                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("id", book.ID);
                        entry.put("title", book.title);
                        result.add(entry);
                    }
                }
            }

            logSearch(topic, matches);

            res.type("application/json");
            return gson.toJson(result);
        });

        // Appendix-style info: GET /info/<id> returns {title, quantity, price}.
        // The full record (id, topic, stock) is included as well so the
        // bundled web page can use the same endpoint.
        get("/info/:id", (req, res) -> {
            Integer id = getId(req);

            if (id == null) {
                return error(res, 400, "Invalid book ID");
            }

            synchronized (lock) {
                Book book = findBook(id);

                if (book == null) {
                    System.out.println("[info]   book " + id + " not found");
                    return error(res, 404, "Book not found");
                }

                System.out.println("[info]   " + book.describe());

                Map<String, Object> info = new LinkedHashMap<>();
                info.put("title", book.title);
                info.put("quantity", book.stock);
                info.put("price", book.price);
                info.put("id", book.ID);
                info.put("topic", book.topic);
                info.put("stock", book.stock);

                res.type("application/json");
                return gson.toJson(info);
            }
        });

        // query-by-item: GET /catalog/books/<id> returns the full record.
        get("/catalog/books/:id", (req, res) -> {
            Integer id = getId(req);

            if (id == null) {
                return error(res, 400, "Invalid book ID");
            }

            synchronized (lock) {
                Book book = findBook(id);

                if (book == null) {
                    return error(res, 404, "Book not found");
                }

                System.out.println("[info]   " + book.describe());

                res.type("application/json");
                return gson.toJson(book);
            }
        });

        // update: change the price. Body: {"price": 12.5}.
        // The old value is restored if the file cannot be saved.
        put("/catalog/books/:id/price", (req, res) -> {
            if (!isPrimary()) {
                return forwardToPrimary(req, res);
            }

            Integer id = getId(req);

            if (id == null) {
                return error(res, 400, "Invalid book ID");
            }

            PriceUpdate update;

            try {
                update = gson.fromJson(req.body(), PriceUpdate.class);
            } catch (Exception e) {
                return error(res, 400, "Invalid price");
            }

            if (update == null || !Double.isFinite(update.price)
                    || update.price < 0) {
                return error(res, 400, "Invalid price");
            }

            synchronized (lock) {
                Book book = findBook(id);

                if (book == null) {
                    return error(res, 404, "Book not found");
                }

                // Cache consistency: invalidate BEFORE the write.
                if (!invalidateCache(id)) {
                    return error(res, 503, "Could not invalidate cache");
                }

                double oldPrice = book.price;
                book.price = update.price;

                try {
                    saveBooks();
                } catch (IOException e) {
                    book.price = oldPrice;
                    return error(res, 500, "Could not save books");
                }

                System.out.println("[update] price of book " + id
                        + ": " + oldPrice + " -> " + update.price);

                replicateToPeers(book);

                res.type("application/json");
                return gson.toJson(book);
            }
        });

        // update: change the stock. Body: {"stock": 10} sets it,
        // {"delta": 5} / {"delta": -2} increases / decreases it.
        put("/catalog/books/:id/stock", (req, res) -> {
            if (!isPrimary()) {
                return forwardToPrimary(req, res);
            }

            Integer id = getId(req);

            if (id == null) {
                return error(res, 400, "Invalid book ID");
            }

            StockUpdate update;

            try {
                update = gson.fromJson(req.body(), StockUpdate.class);
            } catch (Exception e) {
                return error(res, 400, "Invalid stock");
            }

            // Exactly one of "stock" and "delta" must be given.
            if (update == null
                    || (update.stock == null) == (update.delta == null)
                    || (update.stock != null && update.stock < 0)) {
                return error(res, 400, "Invalid stock");
            }

            synchronized (lock) {
                Book book = findBook(id);

                if (book == null) {
                    return error(res, 404, "Book not found");
                }

                int oldStock = book.stock;
                int newStock = update.stock != null
                        ? update.stock : oldStock + update.delta;

                if (newStock < 0) {
                    return error(res, 400, "Stock cannot be negative");
                }

                // Cache consistency: invalidate BEFORE the write.
                if (!invalidateCache(id)) {
                    return error(res, 503, "Could not invalidate cache");
                }

                book.stock = newStock;

                try {
                    saveBooks();
                } catch (IOException e) {
                    book.stock = oldStock;
                    return error(res, 500, "Could not save books");
                }

                System.out.println("[update] stock of book " + id
                        + ": " + oldStock + " -> " + newStock);

                replicateToPeers(book);

                res.type("application/json");
                return gson.toJson(book);
            }
        });

        // Purchase one copy safely: checking and decreasing the stock
        // happen under the same lock, so two buyers can never both get
        // the last copy.
        post("/catalog/books/:id/purchase", (req, res) -> {
            if (!isPrimary()) {
                return forwardToPrimary(req, res);
            }

            Integer id = getId(req);

            if (id == null) {
                return error(res, 400, "Invalid book ID");
            }

            synchronized (lock) {
                Book book = findBook(id);

                if (book == null) {
                    return error(res, 404, "Book not found");
                }

                if (book.stock <= 0) {
                    System.out.println("[purchase] book " + id
                            + " is out of stock");
                    return error(res, 409, "Book is out of stock");
                }

                // Cache consistency: invalidate BEFORE the write.
                if (!invalidateCache(id)) {
                    return error(res, 503, "Could not invalidate cache");
                }

                book.stock--;

                try {
                    saveBooks();
                } catch (IOException e) {
                    book.stock++;
                    return error(res, 500, "Could not save books");
                }

                System.out.println("[purchase] sold one copy of book "
                        + id + ", stock left: " + book.stock);

                replicateToPeers(book);

                res.type("application/json");
                return gson.toJson(book);
            }
        });

        // Internal replication protocol: the primary pushes the new state of
        // a book here after every write. The backup invalidates its own
        // front-end cache entry first, then stores the record.
        put("/internal/replicate", (req, res) -> {
            Book incoming;

            try {
                incoming = gson.fromJson(req.body(), Book.class);
            } catch (Exception e) {
                return error(res, 400, "Invalid book");
            }

            if (incoming == null) {
                return error(res, 400, "Invalid book");
            }

            synchronized (lock) {
                if (!invalidateCache(incoming.ID)) {
                    return error(res, 503, "Could not invalidate cache");
                }

                Book book = findBook(incoming.ID);

                if (book == null) {
                    books.add(incoming);
                } else {
                    book.title = incoming.title;
                    book.topic = incoming.topic;
                    book.price = incoming.price;
                    book.stock = incoming.stock;
                }

                try {
                    saveBooks();
                } catch (IOException e) {
                    return error(res, 500, "Could not save books");
                }

                System.out.println("[replicate] stored book " + incoming.ID
                        + " from primary, stock: " + incoming.stock
                        + ", price: " + incoming.price);
            }

            res.type("application/json");
            return "{\"status\":\"ok\"}";
        });

        System.out.println("Catalog Service is running on port " + PORT
                + (isPrimary() ? " (PRIMARY)" : " (backup of " + PRIMARY_URL + ")"));

        // A backup copies the primary's data at start-up, in case it was
        // down while writes happened. Done after the routes are set up.
        if (!isPrimary()) {
            syncFromPrimary();
        }
    }

    // ---------------- replication helpers ----------------

    private static boolean isPrimary() {
        return PRIMARY_URL.isBlank();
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

    /** Backup -> primary: relay a client write unchanged and return the reply. */
    private static String forwardToPrimary(spark.Request req, spark.Response res)
            throws Exception {

        String body = req.body();

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(PRIMARY_URL + req.pathInfo()))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(req.requestMethod(), body == null || body.isEmpty()
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));

        HttpResponse<String> reply = http.send(
                builder.build(), HttpResponse.BodyHandlers.ofString());

        System.out.println("[forward] " + req.requestMethod() + " "
                + req.pathInfo() + " -> primary: " + reply.statusCode());

        res.type("application/json");
        res.status(reply.statusCode());
        return reply.body();
    }

    /**
     * Server-push invalidation: ask the front-end to drop this book from
     * its cache. Returns false if the front-end could not be reached, so
     * the caller refuses the write rather than risk a stale cache.
     * With no FRONTEND_URL configured (no cache) it does nothing.
     */
    private static boolean invalidateCache(int id) {
        if (FRONTEND_URL.isBlank()) {
            return true;
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(FRONTEND_URL + "/cache/invalidate/" + id))
                    .timeout(Duration.ofSeconds(2))
                    .DELETE()
                    .build();

            HttpResponse<String> reply = http.send(
                    request, HttpResponse.BodyHandlers.ofString());

            System.out.println("[invalidate] book " + id
                    + " -> front-end " + reply.statusCode());

            return reply.statusCode() == 200;
        } catch (Exception e) {
            System.err.println("[invalidate] failed for book " + id
                    + ": " + e.getMessage());
            return false;
        }
    }

    /** Primary -> backups: push the new state of a book (call under the lock). */
    private static void replicateToPeers(Book book) {
        String json = gson.toJson(book);

        for (String peer : PEER_URLS) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(peer + "/internal/replicate"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(json))
                        .build();

                HttpResponse<String> reply = http.send(
                        request, HttpResponse.BodyHandlers.ofString());

                System.out.println("[replicate] book " + book.ID + " -> "
                        + peer + ": " + reply.statusCode());
            } catch (Exception e) {
                // The backup is down: keep serving; it re-syncs on restart.
                System.err.println("[replicate] could not reach " + peer
                        + ": " + e.getMessage());
            }
        }
    }

    /** Backup start-up: copy the whole catalog from the primary. */
    private static void syncFromPrimary() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(PRIMARY_URL + "/catalog/books"))
                        .timeout(Duration.ofSeconds(3))
                        .GET().build();

                HttpResponse<String> reply = http.send(
                        request, HttpResponse.BodyHandlers.ofString());

                Type type = new TypeToken<List<Book>>() {}.getType();
                List<Book> fresh = gson.fromJson(reply.body(), type);

                if (reply.statusCode() == 200 && fresh != null
                        && !fresh.isEmpty()) {
                    synchronized (lock) {
                        books.clear();
                        books.addAll(fresh);
                        saveBooks();
                    }
                    System.out.println("[sync] copied " + fresh.size()
                            + " books from the primary");
                    return;
                }
            } catch (Exception e) {
                // primary not up yet: wait and retry
            }

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }

        System.err.println("[sync] primary not reachable, using local data");
    }

    // Find a book using its ID (call while holding the lock).
    private static Book findBook(int id) {
        for (Book book : books) {
            if (book.ID == id) {
                return book;
            }
        }
        return null;
    }

    // Read the book ID from the request; null if it is not a number.
    private static Integer getId(spark.Request req) {
        try {
            return Integer.parseInt(req.params(":id"));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // Return an error response as JSON.
    private static String error(spark.Response res, int status, String message) {
        res.status(status);
        res.type("application/json");
        return "{\"error\":\"" + message + "\"}";
    }

    // Print search results as a small table in the server log.
    private static void logSearch(String topic, List<Book> matches) {
        System.out.println("[search] topic \"" + topic + "\" -> "
                + matches.size() + " result(s)");
        for (Book book : matches) {
            System.out.println("         " + book.describe());
        }
    }

    // Load books from data/books.json at start-up. If the file is missing
    // or empty, create the four initial books and save them.
    private static void loadBooks() {
        try {
            Files.createDirectories(DATA_FILE.getParent());

            if (Files.exists(DATA_FILE) && Files.size(DATA_FILE) > 0) {
                Type type = new TypeToken<List<Book>>() {}.getType();

                List<Book> savedBooks = gson.fromJson(
                        Files.readString(DATA_FILE), type);

                if (savedBooks != null && !savedBooks.isEmpty()) {
                    books.addAll(savedBooks);
                    System.out.println("Books loaded from " + DATA_FILE);
                    return;
                }
            }

            // Add default books if the file is empty.
            books.add(new Book(1,
                    "How to get a good grade in DOS in 40 minutes a day",
                    "distributed systems", 20, 10));

            books.add(new Book(2,
                    "RPCs for Noobs",
                    "distributed systems", 25, 8));

            books.add(new Book(3,
                    "Xen and the Art of Surviving Undergraduate School",
                    "undergraduate school", 30, 5));

            books.add(new Book(4,
                    "Cooking for the Impatient Undergrad",
                    "undergraduate school", 15, 7));

            // Lab 2: three new books from the spring-break sale.
            books.add(new Book(5,
                    "How to finish Project 3 on time",
                    "distributed systems", 18, 10));

            books.add(new Book(6,
                    "Why theory classes are so hard.",
                    "undergraduate school", 22, 6));

            books.add(new Book(7,
                    "Spring in the Pioneer Valley",
                    "undergraduate school", 12, 9));

            saveBooks();

        } catch (Exception e) {
            throw new RuntimeException("Could not load books", e);
        }
    }

    // Save books to the JSON file (call while holding the lock).
    private static void saveBooks() throws IOException {
        Files.writeString(
                DATA_FILE,
                gson.toJson(books),
                StandardCharsets.UTF_8
        );
    }

    // JSON body of the price update request.
    private static class PriceUpdate {
        double price;
    }

    // JSON body of the stock update request: exactly one field is set.
    private static class StockUpdate {
        Integer stock;
        Integer delta;
    }
}
