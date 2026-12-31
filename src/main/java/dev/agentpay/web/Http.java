package dev.agentpay.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentpay.core.Json;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Thin layer over the JDK web server. Replace this package to move to Spring Boot. */
public final class Http {
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private Http() {}

    public record Request(String method, String path, Map<String, String> query, Map<String, String> headers, String body) {
        /** Null when absent. A header sent twice is treated as absent, so that nobody can hide behind the other. */
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    public record Response(int status, String contentType, String body) {
        public static Response json(int status, JsonNode body) {
            return new Response(status, "application/json", Json.write(body));
        }

        public static Response error(int status, String message) {
            return json(status, Json.object().put("error", message));
        }

        public static Response html(int status, String body) {
            return new Response(status, "text/html; charset=utf-8", body);
        }

        /** After a form post, so that reloading the page does not send the form again. */
        public static Response redirect(String path) {
            return new Response(303, path, "");
        }
    }

    public interface Handler {
        Response handle(Request request) throws Exception;
    }

    public record Running(HttpServer server, ExecutorService threads) implements AutoCloseable {
        public int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }

    public static Running start(String host, int port, Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        ExecutorService threads = Executors.newFixedThreadPool(8);
        server.setExecutor(threads);
        server.createContext("/", exchange -> serve(exchange, handler));
        server.start();
        return new Running(server, threads);
    }

    public static Map<String, String> parseForm(String text) {
        Map<String, String> fields = new HashMap<>();
        for (String pair : text == null || text.isEmpty() ? new String[0] : text.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                fields.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return fields;
    }

    private static void serve(HttpExchange exchange, Handler handler) throws IOException {
        try (exchange) {
            Response response = respond(exchange, handler);
            boolean redirect = response.status() == 303;
            var headers = exchange.getResponseHeaders();
            headers.set(redirect ? "Location" : "Content-Type", response.contentType());
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Content-Security-Policy",
                    "default-src 'none'; script-src 'self'; connect-src 'self'; "
                    + "style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'");
            byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        }
    }

    private static Map<String, String> headers(HttpExchange exchange) {
        Map<String, String> headers = new HashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (values.size() == 1) {
                headers.put(name.toLowerCase(Locale.ROOT), values.get(0));
            }
        });
        return headers;
    }

    private static Response respond(HttpExchange exchange, Handler handler) {
        try {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                return Response.error(413, "Request too large");
            }
            return handler.handle(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    parseForm(exchange.getRequestURI().getRawQuery()),
                    headers(exchange),
                    new String(body, StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            return Response.error(400, e.getMessage());
        } catch (Exception e) {
            System.err.println("Request failed: " + e);
            return Response.error(500, "Internal error");
        }
    }
}
