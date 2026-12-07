package pl.ksef.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Scanner;

public class SessionClose {
    
    public static void main(String[] args) {
        // Każdy błąd zwracany jako JSON {"success": false, "error": ...} z kodem wyjścia 0 –
        // moduł Odoo przy kodzie różnym od 0 nie czyta wyniku.
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> result;
        try {
            result = run(args, om);
        } catch (Exception e) {
            result = new java.util.LinkedHashMap<>();
            result.put("success", false);
            String msg = (e instanceof com.fasterxml.jackson.core.JsonProcessingException)
                    ? ((com.fasterxml.jackson.core.JsonProcessingException) e).getOriginalMessage()
                    : e.getMessage();
            result.put("error", e.getClass().getSimpleName() + ": " + msg);
        }
        try {
            System.out.println(om.writeValueAsString(result));
        } catch (Exception e) {
            System.out.println("{\"success\":false,\"error\":\"Cannot serialize result\"}");
        }
    }

    private static Map<String, Object> run(String[] args, ObjectMapper om) throws Exception {
        JsonNode inputData;
        
        // 1. Sprawdź czy dane są przekazywane przez stdin
        Scanner scanner = new Scanner(System.in, "UTF-8").useDelimiter("\\A");
        if (scanner.hasNext()) {
            // Przetwórz dane z stdin (format JSON z Odoo)
            String jsonInput = scanner.next();
            inputData = om.readTree(jsonInput);
            // Wejście zawiera tokeny – nie zapisywać go na dysk ani do logu.
            
        } else if (args.length >= 2 && "--session-runtime".equals(args[0])) {
            // Kompatybilność wsteczna: odczyt z pliku
            Path sessionFile = Path.of(args[1]);
            String json = Files.readString(sessionFile);
            inputData = om.readTree(json);
            System.err.println("[INFO] Using legacy file input mode");
        } else {
            throw new IllegalArgumentException("Empty input – expected JSON on stdin "
                    + "(or --session-runtime <session_runtime.json>)");
        }
        if (inputData == null || !inputData.isObject()) {
            throw new IllegalArgumentException("Input must be a JSON object");
        }
        
        // 2. Parsuj dane wejściowe zgodnie ze strukturą Odoo
        String baseUrl = null;
        String referenceNumber = null;
        String accessToken = null;
        
        // Tryb 1: Nowy format (od Odoo przez stdin)
        if (inputData.has("runtime") && inputData.has("context") && inputData.has("tokens")) {
            // Format zgodny z SessionRuntimeContext
            JsonNode runtime = inputData.get("runtime");
            JsonNode context = inputData.get("context");
            JsonNode tokens = inputData.get("tokens");
            
            baseUrl = runtime.has("baseUrl") ? runtime.get("baseUrl").asText() : null;
            accessToken = tokens.has("accessToken") ? tokens.get("accessToken").asText() : null;
            
            // Pobierz referenceNumber z różnych możliwych źródeł
            if (inputData.has("session")) {
                JsonNode session = inputData.get("session");
                referenceNumber = session.has("referenceNumber") ? 
                    session.get("referenceNumber").asText() : null;
            }
            
            // Jeśli nie ma w session, sprawdź w params
            if (referenceNumber == null && inputData.has("params")) {
                JsonNode params = inputData.get("params");
                referenceNumber = params.has("reference_number") ? 
                    params.get("reference_number").asText() : null;
            }
            
            // Jeśli nadal nie ma, sprawdź context.referenceNumber
            if (referenceNumber == null && context.has("referenceNumber")) {
                referenceNumber = context.get("referenceNumber").asText();
            }
            
        } else if (inputData.has("operation") && "close_session".equals(inputData.get("operation").asText())) {
            // Tryb 2: Format ujednolicony (od Odoo)
            if (inputData.has("context")) {
                JsonNode context = inputData.get("context");
                accessToken = context.has("tokens") && context.get("tokens").has("accessToken") ?
                    context.get("tokens").get("accessToken").asText() : null;
            }
            
            if (inputData.has("params")) {
                JsonNode params = inputData.get("params");
                referenceNumber = params.has("reference_number") ? 
                    params.get("reference_number").asText() : null;
            }
            
            if (inputData.has("config")) {
                JsonNode config = inputData.get("config");
                // Ustal baseUrl na podstawie środowiska
                String environment = config.has("environment") ? 
                    config.get("environment").asText() : "test";
				baseUrl = config.has("base_url") ? config.get("base_url").asText() : null;
            }
        }
        
        // 3. Walidacja wymaganych pól
        if (inputData.has("operation") && !"close_session".equals(inputData.get("operation").asText())) {
            throw new IllegalArgumentException("Invalid operation. Expected 'close_session'");
        }
        if (baseUrl == null || baseUrl.isEmpty()) {
            // Bez domyślnego adresu – nie zgadujemy środowiska (test / produkcja).
            throw new IllegalArgumentException("Missing base_url (config.base_url or runtime.baseUrl)");
        }
        
        if (referenceNumber == null || referenceNumber.isEmpty()) {
            throw new IllegalArgumentException("Missing referenceNumber for session close");
        }
        
        if (accessToken == null || accessToken.isEmpty()) {
            throw new IllegalArgumentException("Missing accessToken for session close");
        }
        
        // 4. Wyślij żądanie zamknięcia sesji
        String url = normalizeBaseUrl(baseUrl) + "/sessions/online/" + referenceNumber + "/close";
        
        System.err.println("[INFO] Closing session: " + referenceNumber);
        System.err.println("[INFO] URL: " + url);
        
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        
        // 5. Zaloguj odpowiedź
        System.err.println("=== CLOSE SESSION RESPONSE ===");
        System.err.println("HTTP Status: " + resp.statusCode());
        // Treść odpowiedzi nie trafia do stderr (może zawierać tokeny) – jest w wyniku przy błędzie.
        
        // 6. Sprawdź status odpowiedzi
        int status = resp.statusCode();
        boolean success = (status == 202 || status == 204);
        
        // 7. Przygotuj odpowiedź dla Odoo
        Map<String, Object> result = new java.util.HashMap<>();
        result.put("success", success);
        result.put("httpStatus", status);
        result.put("referenceNumber", referenceNumber);
        
        if (success) {
            result.put("message", "Session closed successfully");
            
            // Dodaj odświeżone tokeny jeśli są w odpowiedzi
            try {
                JsonNode responseJson = om.readTree(resp.body());
                if (responseJson.has("tokens")) {
                    result.put("tokens", responseJson.get("tokens"));
                }
            } catch (Exception e) {
                // Ignore parsing errors
            }
        } else {
            result.put("error", "Failed to close session: HTTP " + status);
            result.put("response", resp.body());
        }
        
        // 8. Wynik dla Odoo (stdout drukuje main)
        return result;
    }
    
    private static String normalizeBaseUrl(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
    
    // DTO klasy dla parsowania
    public static class SessionRuntimeContext {
        public Runtime runtime;
        public Context context;
        public SessionData session;
        public EncryptionDebug encryptionDebug;
        public Tokens tokens;
        
        public static class Runtime {
            public String baseUrl;
            public String integrationMode;
            public String mfPublicKeyPath;
        }
        
        public static class Context {
            public String nip;
        }
        
        public static class SessionData {
            public String referenceNumber;
            public String validUntil;
        }
        
        public static class EncryptionDebug {
            public String aesKeyBase64;
            public String ivBase64;
        }
        
        public static class Tokens {
            public String accessToken;
            public String accessTokenValidUntil;
            public String refreshToken;
            public String refreshTokenValidUntil;
        }
    }
}
