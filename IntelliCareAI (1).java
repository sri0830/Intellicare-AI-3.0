import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IntelliCare AI 3.0 - Java Backend Server
 * Provides /api/chat (Gemini API + Hindsight Memory Recall/Retain + Daily Credits),
 * /api/complaints (AI Auto-Priority + Day-to-Day Tracking), and /api/history endpoints.
 *
 * Run:
 *   javac IntelliCareAI.java
 *   java IntelliCareAI
 *
 * Server starts on http://127.0.0.1:5000
 */
public class IntelliCareAI {

    private static final int PORT = 5000;
    private static final int DAILY_CREDIT_LIMIT = 10;

    // Configuration: set GEMINI_API_KEY (and optionally HINDSIGHT_API_KEY) as environment variables. Never hardcode keys.
    private static final String DEFAULT_GEMINI_KEY = System.getenv().getOrDefault(
            "GEMINI_API_KEY", "");
    private static final String HINDSIGHT_BASE_URL = System.getenv().getOrDefault(
            "HINDSIGHT_URL", "https://api.hindsight.ai");
    private static final String HINDSIGHT_BANK_ID = System.getenv().getOrDefault(
            "HINDSIGHT_BANK_ID", "intellicare-ai-3");
    private static final String HINDSIGHT_API_KEY = System.getenv().getOrDefault(
            "HINDSIGHT_API_KEY", "");

    private static final String[] GEMINI_MODELS = {
            "gemini-3.5-flash-lite", "gemini-3.5-flash", "gemini-3-flash-preview"
    };

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
    private static final Map<String, Integer> DAILY_CREDITS_USED = new ConcurrentHashMap<>();
    private static final List<Complaint> COMPLAINTS = Collections.synchronizedList(new ArrayList<>());
    private static final List<ChatHistoryEntry> CHAT_HISTORY = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/api/chat", new ChatHandler());
        server.createContext("/api/complaints", new ComplaintHandler());
        server.createContext("/api/history", new HistoryHandler());
        server.createContext("/api/credits", new CreditsHandler());
        server.setExecutor(null);
        server.start();
        System.out.println("IntelliCare AI 3.0 Java Server running at http://127.0.0.1:" + PORT);
    }

    // ==================== HTTP Handlers ====================

    static class ChatHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{"error":"Method not allowed. Use POST."}");
                return;
            }

            String todayKey = LocalDate.now().toString();
            int used = DAILY_CREDITS_USED.getOrDefault(todayKey, 0);
            if (used >= DAILY_CREDIT_LIMIT) {
                sendJson(exchange, 429, "{"error":"Daily AI credit limit reached (0 / " + DAILY_CREDIT_LIMIT + "). Resets tomorrow."}");
                return;
            }

            String body = readBody(exchange);
            String message = extractJsonString(body, "message");
            String category = extractJsonString(body, "category");

            if (message == null || message.trim().isEmpty()) {
                sendJson(exchange, 400, "{"error":"Missing 'message' field."}");
                return;
            }

            // 1. Recall from Hindsight Memory
            List<String> memories = recallFromHindsight(message);
            String memoryContext = memories.isEmpty() ? "" : "
[Hindsight Recalled Memory]:
- " + String.join("
- ", memories);

            // 2. Call Gemini API
            long start = System.currentTimeMillis();
            String reply = callGeminiApi(message, category, memoryContext);
            long latency = System.currentTimeMillis() - start;

            if (reply == null || reply.isEmpty()) {
                sendJson(exchange, 502, "{"error":"Failed to get a response from Gemini API."}");
                return;
            }

            // 3. Retain in Hindsight, deduct credit & record history
            retainToHindsight(message, reply, category);
            DAILY_CREDITS_USED.put(todayKey, used + 1);
            int remaining = Math.max(0, DAILY_CREDIT_LIMIT - (used + 1));

            CHAT_HISTORY.add(0, new ChatHistoryEntry(
                    "hist-" + System.currentTimeMillis(),
                    message,
                    reply,
                    category != null ? category : "General Tech",
                    LocalDate.now().toString()
            ));

            String responseJson = "{"
                    + ""response":" + toJsonString(reply) + ","
                    + ""latencyMs":" + latency + ","
                    + ""creditsRemaining":" + remaining + ","
                    + ""creditsLimit":" + DAILY_CREDIT_LIMIT
                    + "}";
            sendJson(exchange, 200, responseJson);
        }
    }

    static class ComplaintHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                StringBuilder sb = new StringBuilder("[");
                synchronized (COMPLAINTS) {
                    for (int i = 0; i < COMPLAINTS.size(); i++) {
                        if (i > 0) sb.append(",");
                        sb.append(COMPLAINTS.get(i).toJson());
                    }
                }
                sb.append("]");
                sendJson(exchange, 200, sb.toString());
                return;
            }

            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                String body = readBody(exchange);
                String name = extractJsonString(body, "name");
                String contact = extractJsonString(body, "contact");
                String category = extractJsonString(body, "category");
                String model = extractJsonString(body, "model");
                String issue = extractJsonString(body, "issue");

                if (name == null || contact == null || model == null || issue == null || issue.length() < 5) {
                    sendJson(exchange, 400, "{"error":"Please provide name, contact, model, and issue description."}");
                    return;
                }

                SeverityResult sev = analyzeSeverity(issue);
                String ticketId = "IC-2026-" + (1000 + new Random().nextInt(9000));
                LocalDate created = LocalDate.now();
                LocalDate eta = created.plusDays(sev.slaDays);

                Complaint c = new Complaint(ticketId, name, contact,
                        category != null ? category : "Smartphones",
                        model, sev.priority, sev.slaDays, issue,
                        created.toString(), eta.toString());
                COMPLAINTS.add(0, c);
                sendJson(exchange, 201, c.toJson());
                return;
            }

            sendJson(exchange, 405, "{"error":"Method not allowed."}");
        }
    }

    static class HistoryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            StringBuilder sb = new StringBuilder("[");
            synchronized (CHAT_HISTORY) {
                for (int i = 0; i < CHAT_HISTORY.size(); i++) {
                    if (i > 0) sb.append(",");
                    sb.append(CHAT_HISTORY.get(i).toJson());
                }
            }
            sb.append("]");
            sendJson(exchange, 200, sb.toString());
        }
    }

    static class CreditsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            addCorsHeaders(exchange);
            String todayKey = LocalDate.now().toString();
            int used = DAILY_CREDITS_USED.getOrDefault(todayKey, 0);
            int remaining = Math.max(0, DAILY_CREDIT_LIMIT - used);
            sendJson(exchange, 200, "{"used":" + used + ","remaining":" + remaining + ","limit":" + DAILY_CREDIT_LIMIT + "}");
        }
    }

    // ==================== Gemini & Hindsight Integration ====================

    private static String callGeminiApi(String prompt, String category, String memoryContext) {
        String today = LocalDate.now().format(DateTimeFormatter.ofPattern("MMMM d, yyyy"));
        String systemPrompt = "You are IntelliCare AI 3.0 (Live 2026 Edition), a fast, up-to-date electronics & gadget customer support assistant. "
                + "Current date: " + today + ". Reply concisely with step-by-step solutions in the same language the user uses (English, Telugu, or Hindi)."
                + memoryContext;

        String formattedPrompt = (category != null && !category.isEmpty())
                ? "[Category: " + category + "] " + prompt
                : prompt;

        String reqBody = "{"
                + ""systemInstruction":{"parts":[{"text":" + toJsonString(systemPrompt) + "}]},"
                + ""generationConfig":{"maxOutputTokens":1024,"temperature":0.6},"
                + ""contents":[{"role":"user","parts":[{"text":" + toJsonString(formattedPrompt) + "}]}]"
                + "}";

        if (DEFAULT_GEMINI_KEY.isEmpty()) {
            System.err.println("GEMINI_API_KEY environment variable is not set.");
            return null;
        }

        for (String model : GEMINI_MODELS) {
            try {
                String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                        + ":generateContent?key=" + URLEncoder.encode(DEFAULT_GEMINI_KEY, StandardCharsets.UTF_8);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(reqBody, StandardCharsets.UTF_8))
                        .build();

                HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    String text = extractJsonString(response.body(), "text");
                    if (text != null && !text.isEmpty()) return text;
                }
            } catch (Exception ignored) {
                // Fall back to next model
            }
        }
        return null;
    }

    private static List<String> recallFromHindsight(String query) {
        List<String> results = new ArrayList<>();
        try {
            String url = HINDSIGHT_BASE_URL.replaceAll("/+$", "")
                    + "/v1/default/banks/" + URLEncoder.encode(HINDSIGHT_BANK_ID, StandardCharsets.UTF_8)
                    + "/memories/recall";
            String payload = "{"query":" + toJsonString(query) + ","budget":"mid","max_tokens":1024}";
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (!HINDSIGHT_API_KEY.isEmpty()) {
                builder.header("Authorization", "Bearer " + HINDSIGHT_API_KEY);
                builder.header("X-API-Key", HINDSIGHT_API_KEY);
            }
            HttpResponse<String> res = HTTP_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                String content = extractJsonString(res.body(), "content");
                if (content != null && !content.isEmpty()) results.add(content);
            }
        } catch (Exception ignored) {
            // Non-blocking fallback
        }
        return results;
    }

    private static void retainToHindsight(String userPrompt, String assistantReply, String category) {
        try {
            String url = HINDSIGHT_BASE_URL.replaceAll("/+$", "")
                    + "/v1/default/banks/" + URLEncoder.encode(HINDSIGHT_BANK_ID, StandardCharsets.UTF_8)
                    + "/memories";
            String content = (category != null && !category.isEmpty() ? "[Category: " + category + "] " : "")
                    + "User: " + userPrompt + "
Assistant: " + assistantReply;
            String payload = "{"items":[{"content":" + toJsonString(content) + ","tags":["intellicare-3.0"]}]}";
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (!HINDSIGHT_API_KEY.isEmpty()) {
                builder.header("Authorization", "Bearer " + HINDSIGHT_API_KEY);
                builder.header("X-API-Key", HINDSIGHT_API_KEY);
            }
            HTTP_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
            // Non-blocking retain
        }
    }

    // ==================== AI Auto-Priority Severity Analyzer ====================

    static class SeverityResult {
        final String priority;
        final int slaDays;
        SeverityResult(String priority, int slaDays) {
            this.priority = priority;
            this.slaDays = slaDays;
        }
    }

    private static SeverityResult analyzeSeverity(String issueText) {
        String text = issueText.toLowerCase();
        String[] highKeywords = {
                "not working", "not turning on", "dead", "switched off", "turns off", "shut down",
                "not charging", "burn", "smoke", "spark", "fire", "water", "liquid", "cracked",
                "broken", "black screen", "no display", "motherboard", "swollen", "bootloop",
                "overheating", "emergency", "urgent", "no power", "blue screen", "bsod"
        };
        String[] modKeywords = {
                "slow", "lag", "hang", "freeze", "battery drain", "heating", "hot", "wifi",
                "bluetooth", "disconnect", "audio", "speaker", "mic", "camera", "blur",
                "flicker", "glitch", "crash", "network", "keyboard", "touch", "port", "update"
        };

        for (String k : highKeywords) {
            if (text.contains(k)) return new SeverityResult("High", 3);
        }
        for (String k : modKeywords) {
            if (text.contains(k)) return new SeverityResult("Moderate", 5);
        }
        if (text.length() > 90) return new SeverityResult("Moderate", 5);
        return new SeverityResult("Low", 7);
    }

    // ==================== Data Models ====================

    static class Complaint {
        final String id, name, contact, category, model, priority, issue, createdAt, etaDate;
        final int slaDays;

        Complaint(String id, String name, String contact, String category, String model,
                  String priority, int slaDays, String issue, String createdAt, String etaDate) {
            this.id = id; this.name = name; this.contact = contact; this.category = category;
            this.model = model; this.priority = priority; this.slaDays = slaDays;
            this.issue = issue; this.createdAt = createdAt; this.etaDate = etaDate;
        }

        String toJson() {
            return "{"
                    + ""id":" + toJsonString(id) + ","
                    + ""name":" + toJsonString(name) + ","
                    + ""contact":" + toJsonString(contact) + ","
                    + ""category":" + toJsonString(category) + ","
                    + ""model":" + toJsonString(model) + ","
                    + ""priority":" + toJsonString(priority) + ","
                    + ""slaDays":" + slaDays + ","
                    + ""issue":" + toJsonString(issue) + ","
                    + ""createdAt":" + toJsonString(createdAt) + ","
                    + ""etaDate":" + toJsonString(etaDate)
                    + "}";
        }
    }

    static class ChatHistoryEntry {
        final String id, question, answer, category, timestamp;
        ChatHistoryEntry(String id, String question, String answer, String category, String timestamp) {
            this.id = id; this.question = question; this.answer = answer;
            this.category = category; this.timestamp = timestamp;
        }
        String toJson() {
            return "{"
                    + ""id":" + toJsonString(id) + ","
                    + ""question":" + toJsonString(question) + ","
                    + ""answer":" + toJsonString(answer) + ","
                    + ""category":" + toJsonString(category) + ","
                    + ""timestamp":" + toJsonString(timestamp)
                    + "}";
        }
    }

    // ==================== HTTP & Minimal JSON Helpers ====================

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String toJsonString(String s) {
        if (s == null) return "null";
        String escaped = s.replace("\", "\\")
                .replace(""", "\"")
                .replace("
", "\n")
                .replace("
", "\r")
                .replace("	", "\t");
        return """ + escaped + """;
    }

    private static String extractJsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\s*:\s*\"((?:\\.|[^\"\\])*)\"");
        Matcher m = p.matcher(json);
        if (m.find()) {
            return m.group(1)
                    .replace("\n", "
")
                    .replace("\r", "
")
                    .replace("\t", "	")
                    .replace("\"", """)
                    .replace("\\", "\");
        }
        return null;
    }
}
