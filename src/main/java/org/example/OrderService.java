
package org.example;

import static spark.Spark.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Order microservice (back-end tier, default port 4569).
 *
 * Receives purchase requests, asks the catalog service to sell one copy
 * (the catalog checks the stock and decrements it atomically), and on
 * success appends the order to data/orders.json and prints
 * "bought book <title>".
 */
public class OrderService {

    private static final Gson gson = new Gson();

    // HTTP client used to call the catalog service.
    private static final HttpClient client =
            HttpClient.newHttpClient();

    // Where the catalog service lives. Defaults to the docker compose name,
    // but can point to any machine, e.g. CATALOG_URL=http://10.0.0.5:4567
    // Lab 2: CATALOG_URL may list several catalog replicas, comma-separated.
    // Purchases are spread over them round-robin; if one is down the next
    // one is tried.
    private static final List<String> CATALOG_URLS = splitUrls(
            System.getenv().getOrDefault("CATALOG_URL", "http://catalog:4567"));

    private static final AtomicInteger nextCatalog = new AtomicInteger();

    // The other order replica(s): every new order is pushed to them so all
    // replicas keep the same order history.
    private static final List<String> PEER_URLS = splitUrls(
            System.getenv().getOrDefault("PEER_URLS", ""));

    private static List<String> splitUrls(String csv) {
        List<String> urls = new ArrayList<>();
        for (String part : csv.split(",")) {
            if (!part.isBlank()) {
                urls.add(part.trim());
            }
        }
        return urls;
    }

    /** Send the purchase to a catalog replica (round-robin, with fail-over). */
    private static HttpResponse<String> purchaseAtCatalog(String id)
            throws Exception {

        int start = Math.floorMod(nextCatalog.getAndIncrement(),
                CATALOG_URLS.size());
        Exception last = null;

        for (int i = 0; i < CATALOG_URLS.size(); i++) {
            String base = CATALOG_URLS.get((start + i) % CATALOG_URLS.size());

            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(base + "/catalog/books/" + id
                                + "/purchase"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();

                return client.send(request,
                        HttpResponse.BodyHandlers.ofString());
            } catch (java.io.IOException e) {
                last = e;
                System.err.println("[order] catalog " + base
                        + " unreachable: " + e.getMessage());
            }
        }

        throw last;
    }

    /** Push a new order to the other order replica(s). */
    private static void replicateOrder(JsonObject order) {
        for (String peer : PEER_URLS) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(peer + "/internal/order"))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                gson.toJson(order)))
                        .build();

                HttpResponse<String> reply = client.send(
                        request, HttpResponse.BodyHandlers.ofString());

                System.out.println("[replicate] order "
                        + order.get("orderId").getAsString() + " -> " + peer
                        + ": " + reply.statusCode());
            } catch (Exception e) {
                System.err.println("[replicate] could not reach " + peer
                        + ": " + e.getMessage());
            }
        }
    }

    private static final int PORT = Integer.parseInt(
            System.getenv().getOrDefault("PORT", "4569"));

    private static final Path ORDERS_FILE = Path.of(
            System.getenv().getOrDefault("DATA_DIR", "data"), "orders.json");

    // All orders received so far; guarded by synchronized (orders).
    private static final List<JsonObject> orders =
            Collections.synchronizedList(new ArrayList<>());

    // Load previously saved orders from disk.
    private static void loadOrders() throws IOException {
        synchronized (orders) {
            if (!Files.exists(ORDERS_FILE)) {
                Files.createDirectories(ORDERS_FILE.getParent());
                Files.writeString(ORDERS_FILE, "[]");
                return;
            }

            String json = Files.readString(ORDERS_FILE);

            Type orderListType =
                    new TypeToken<List<JsonObject>>() {}.getType();

            List<JsonObject> savedOrders =
                    gson.fromJson(json, orderListType);

            orders.clear();

            if (savedOrders != null) {
                orders.addAll(savedOrders);
            }

            System.out.println(
                    "Loaded " + orders.size() + " saved orders");
        }
    }

    // Save all orders to disk.
    // Write to a temp file, then move it over orders.json, so a crash
    // while writing cannot leave a half-written order log.
    private static void saveOrders() throws IOException {
        Files.createDirectories(ORDERS_FILE.getParent());

        Path tempFile = ORDERS_FILE.resolveSibling("orders.tmp");

        Files.writeString(tempFile, gson.toJson(orders));

        try {
            Files.move(
                    tempFile,
                    ORDERS_FILE,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Fall back if atomic move is not supported.
            Files.move(
                    tempFile,
                    ORDERS_FILE,
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static void main(String[] args) throws Exception {

        // Restore the order history before accepting requests.
        loadOrders();

        port(PORT);

        get("/", (req, res) ->
                "Order Service is running on port " + PORT);

        // Purchase one copy of a book.
        // purchase(item_number): ask the catalog to sell one copy, then
        // record the order. Catalog errors (404 unknown book, 409 out of
        // stock) are passed back to the caller unchanged.
        post("/purchase/:id", (req, res) -> {

            String id = req.params(":id");

            if (!id.matches("\\d+")) {
                res.type("application/json");
                res.status(400);
                return "{\"error\":\"Invalid book ID\"}";
            }

            HttpResponse<String> purchaseResponse = purchaseAtCatalog(id);

            res.type("application/json");

            // Forward Catalog errors, including out-of-stock (409).
            if (purchaseResponse.statusCode() != 200) {
                res.status(purchaseResponse.statusCode());
                return purchaseResponse.body();
            }

            JsonObject book = gson.fromJson(
                    purchaseResponse.body(),
                    JsonObject.class);

            JsonObject order = new JsonObject();

            int itemNumber = book.has("itemNumber")
                    ? book.get("itemNumber").getAsInt()
                    : book.get("ID").getAsInt();

            // Unique id so replicas can recognise the same order.
            order.addProperty("orderId",
                    java.util.UUID.randomUUID().toString());
            order.addProperty("itemNumber", itemNumber);
            order.addProperty(
                    "title", book.get("title").getAsString());
            order.addProperty(
                    "price", book.get("price").getAsDouble());
            order.addProperty("status", "SUCCESS");

            synchronized (orders) {
                orders.add(order);

                try {
                    saveOrders();
                } catch (IOException e) {
                    orders.remove(orders.size() - 1);

                    System.err.println(
                            "Could not save order: " + e.getMessage());

                    res.status(500);
                    return "{\"error\":\"Could not save order history\"}";
                }
            }

            System.out.println(
                    "bought book " + order.get("title").getAsString());

            // Keep the other order replica in sync.
            replicateOrder(order);

            res.status(201);
            return gson.toJson(order);
        });

        // Internal replication protocol: a peer replica pushes an order it
        // just recorded. Orders already known (same orderId) are ignored.
        put("/internal/order", (req, res) -> {
            res.type("application/json");

            JsonObject incoming;

            try {
                incoming = gson.fromJson(req.body(), JsonObject.class);
            } catch (Exception e) {
                incoming = null;
            }

            if (incoming == null || !incoming.has("orderId")) {
                res.status(400);
                return "{\"error\":\"Invalid order\"}";
            }

            synchronized (orders) {
                for (JsonObject known : orders) {
                    if (known.has("orderId") && known.get("orderId")
                            .equals(incoming.get("orderId"))) {
                        return "{\"status\":\"duplicate\"}";
                    }
                }

                orders.add(incoming);

                try {
                    saveOrders();
                } catch (IOException e) {
                    orders.remove(orders.size() - 1);
                    res.status(500);
                    return "{\"error\":\"Could not save order\"}";
                }
            }

            System.out.println("[replicate] stored order "
                    + incoming.get("orderId").getAsString());
            return "{\"status\":\"ok\"}";
        });

        // Return all orders, including those loaded from disk.
        // Lists every recorded order (used by the tests).
        get("/orders", (req, res) -> {
            res.type("application/json");

            synchronized (orders) {
                return gson.toJson(orders);
            }
        });

        System.out.println(
                "Order Service is running on port " + PORT);
    }
}
