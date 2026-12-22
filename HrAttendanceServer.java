import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class HrAttendanceServer {
    // Security settings, external-service configuration, and shared server state.
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int PASSWORD_ITERATIONS = 240_000;
    private static final long SESSION_LIFETIME_SECONDS = 8 * 60 * 60;
    private static final long REMEMBERED_SESSION_LIFETIME_SECONDS = 30L * 24 * 60 * 60;
    private static final String SESSION_COOKIE = "HRSESSION";
    private static final String BOOTSTRAP_KEY = System.getenv().getOrDefault("HR_BOOTSTRAP_KEY", "");
    private static final boolean REQUIRE_BOOTSTRAP_KEY = Boolean.parseBoolean(
            System.getenv().getOrDefault("HR_REQUIRE_BOOTSTRAP_KEY", "false")
    );
    private static final String GOOGLE_CLIENT_ID = System.getenv().getOrDefault("HR_GOOGLE_CLIENT_ID", "").trim();
    private static final URI GOOGLE_CERTS_URI = URI.create("https://www.googleapis.com/oauth2/v3/certs");
    private static final HttpClient GOOGLE_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final Pattern JSON_OBJECT = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern JSON_FIELD = Pattern.compile(
            "\"([^\"]+)\"\\s*:\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|(true|false|-?\\d+(?:\\.\\d+)?))"
    );
    private static final Pattern EMAIL_ADDRESS = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern MAX_AGE = Pattern.compile("(?:^|[,\\s])max-age=(\\d+)");
    private static volatile Map<String, PublicKey> GOOGLE_PUBLIC_KEYS = Map.of();
    private static volatile Instant GOOGLE_KEYS_EXPIRY = Instant.EPOCH;
    private static final boolean SECURE_COOKIE = Boolean.parseBoolean(
            System.getenv().getOrDefault("HR_COOKIE_SECURE", "false")
    );
    private static final Path WEB_ROOT = Paths.get("static").toAbsolutePath().normalize();
    private static final Path DATA_PATH = Paths.get(
            System.getenv().getOrDefault("HR_DATA_FILE", Paths.get("data", "attendance.properties").toString())
    ).toAbsolutePath().normalize();
    private static final Store STORE = new Store(DATA_PATH);
    private static final Map<String, Long> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, List<Instant>> LOGIN_FAILURES = new ConcurrentHashMap<>();

    private HrAttendanceServer() {
    }

    // Start the HTTP server and register the API and static-file handlers.
    public static void main(String[] args) throws IOException {
        if (REQUIRE_BOOTSTRAP_KEY && BOOTSTRAP_KEY.isBlank()) {
            throw new IllegalStateException("HR_BOOTSTRAP_KEY must be configured for this deployment.");
        }
        String host = System.getenv().getOrDefault("HR_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault(
                "HR_PORT",
                System.getenv().getOrDefault("PORT", "8080")
        ));
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/api/", HrAttendanceServer::handleApi);
        server.createContext("/", HrAttendanceServer::handleStatic);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        System.out.println("HR attendance is ready at http://" + host + ":" + port);
        System.out.println("Attendance data: " + DATA_PATH);
    }

    // Route API requests, enforce shared checks, and convert failures to HTTP responses.
    private static void handleApi(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("GET".equals(method) && "/api/session".equals(path)) {
                respond(exchange, 200, Map.of(
                        "authenticated", sessionId(exchange) != null,
                        "needsSetup", !STORE.isConfigured(),
                        "needsTermsAcceptance", STORE.needsTermsAcceptance(),
                        "bootstrapKeyRequired", !BOOTSTRAP_KEY.isEmpty(),
                        "googleClientId", GOOGLE_CLIENT_ID
                ));
                return;
            }
            if ("POST".equals(method)) {
                checkOrigin(exchange);
            }
            Map<String, String> form = "POST".equals(method) ? readForm(exchange) : Map.of();
            if ("POST".equals(method) && "/api/bootstrap".equals(path)) {
                bootstrap(exchange, form);
                return;
            }
            if ("POST".equals(method) && "/api/bootstrap/google".equals(path)) {
                bootstrapWithGoogle(exchange, form);
                return;
            }
            if ("POST".equals(method) && "/api/login".equals(path)) {
                login(exchange, form);
                return;
            }
            if ("POST".equals(method) && "/api/login/google".equals(path)) {
                loginWithGoogle(exchange, form);
                return;
            }
            if ("POST".equals(method) && "/api/logout".equals(path)) {
                String session = sessionId(exchange);
                if (session != null) {
                    SESSIONS.remove(session);
                }
                expireCookie(exchange);
                respond(exchange, 200, Map.of("ok", true));
                return;
            }
            if ("GET".equals(method) && "/api/events/public".equals(path)) {
                respond(exchange, 200, STORE.publicEvents());
                return;
            }
            if ("POST".equals(method) && "/api/checkin".equals(path)) {
                checkIn(exchange, form);
                return;
            }

            requireAdmin(exchange);
            if ("GET".equals(method) && "/api/admin/data".equals(path)) {
                respond(exchange, 200, STORE.adminData());
                return;
            }
            if ("POST".equals(method) && "/api/employees".equals(path)) {
                if (!"true".equals(form.get("employeeNoticeAcknowledged"))) {
                    throw new ApiError(400, "Confirm that the employee has been informed before adding their details.");
                }
                respond(exchange, 201, STORE.addEmployee(
                        required(form, "name", 120),
                        required(form, "employeeNumber", 40),
                        required(form, "department", 100),
                        true
                ));
                return;
            }
            if ("POST".equals(method) && "/api/events".equals(path)) {
                respond(exchange, 201, STORE.addEvent(
                        required(form, "name", 120),
                        required(form, "date", 10)
                ));
                return;
            }
            if ("POST".equals(method) && "/api/events/toggle".equals(path)) {
                respond(exchange, 200, STORE.toggleEvent(required(form, "id", 40)));
                return;
            }
            if ("GET".equals(method) && "/api/export.csv".equals(path)) {
                sendCsv(exchange, STORE.attendanceCsv());
                return;
            }
            respond(exchange, 404, Map.of("error", "Not found"));
        } catch (ApiError error) {
            respond(exchange, error.status, Map.of("error", error.getMessage()));
        } catch (IllegalArgumentException error) {
            respond(exchange, 400, Map.of("error", error.getMessage()));
        } catch (Exception error) {
            error.printStackTrace(System.err);
            respond(exchange, 500, Map.of("error", "The request could not be completed."));
        } finally {
            exchange.close();
        }
    }

    // Create the first admin through a local password or verified Google account.
    private static void bootstrap(HttpExchange exchange, Map<String, String> form) throws IOException {
        if (STORE.isConfigured()) {
            throw new ApiError(409, "Admin setup is already complete. Please sign in.");
        }
        requireBootstrapKey(form);
        if (!"true".equals(form.get("termsAccepted"))) {
            throw new ApiError(400, "Review and accept the Terms of Service and Privacy Policy to create the admin account.");
        }
        String email = normalizeEmail(required(form, "email", 254));
        String password = form.getOrDefault("password", "");
        if (password.length() < 8 || password.length() > 200) {
            throw new ApiError(400, "Choose an admin password between 8 and 200 characters.");
        }
        if (!password.equals(form.getOrDefault("confirmPassword", ""))) {
            throw new ApiError(400, "The passwords do not match.");
        }
        if (!STORE.configureAdmin(email, password, Instant.now().toString())) {
            throw new ApiError(409, "Admin setup is already complete. Please sign in.");
        }
        createSession(exchange, false);
        respond(exchange, 201, Map.of("ok", true));
    }

    private static void bootstrapWithGoogle(HttpExchange exchange, Map<String, String> form) throws IOException {
        if (GOOGLE_CLIENT_ID.isEmpty()) {
            throw new ApiError(503, "Google sign-up is not configured. Create the admin account with email and password.");
        }
        if (STORE.isConfigured()) {
            throw new ApiError(409, "Admin setup is already complete. Please sign in.");
        }
        requireBootstrapKey(form);
        if (!"true".equals(form.get("termsAccepted"))) {
            throw new ApiError(400, "Review and accept the Terms of Service and Privacy Policy to create the admin account.");
        }

        String address = exchange.getRemoteAddress().getAddress().getHostAddress();
        ensureLoginAllowed(address);
        String email;
        try {
            email = verifyGoogleCredential(required(form, "credential", 8_192));
        } catch (ApiError error) {
            if (error.status == 401) recordLoginFailure(address);
            throw error;
        }
        if (!STORE.configureGoogleAdmin(email, Instant.now().toString())) {
            throw new ApiError(409, "Admin setup is already complete. Please sign in.");
        }
        clearLoginFailures(address);
        createSession(exchange, "true".equals(form.get("rememberMe")));
        respond(exchange, 201, Map.of("ok", true));
    }

    // Protect first-admin creation when a public host configures a one-time setup key.
    private static void requireBootstrapKey(Map<String, String> form) {
        if (BOOTSTRAP_KEY.isEmpty()) {
            return;
        }
        byte[] expected = BOOTSTRAP_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] provided = form.getOrDefault("bootstrapKey", "").getBytes(StandardCharsets.UTF_8);
        if (!java.security.MessageDigest.isEqual(expected, provided)) {
            throw new ApiError(403, "The deployment setup key is incorrect.");
        }
    }

    // Authenticate admins, enforce login throttling, and manage session cookies.
    private static void login(HttpExchange exchange, Map<String, String> form) throws IOException {
        String address = exchange.getRemoteAddress().getAddress().getHostAddress();
        ensureLoginAllowed(address);
        String email = normalizeEmail(required(form, "email", 254));
        if (!STORE.verifyAdmin(email, form.getOrDefault("password", ""))) {
            recordLoginFailure(address);
            throw new ApiError(401, "Email or password is incorrect.");
        }
        requireTermsAcceptance(form);
        clearLoginFailures(address);
        createSession(exchange, "true".equals(form.get("rememberMe")));
        respond(exchange, 200, Map.of("ok", true));
    }

    private static void loginWithGoogle(HttpExchange exchange, Map<String, String> form) throws IOException {
        if (GOOGLE_CLIENT_ID.isEmpty()) {
            throw new ApiError(503, "Google sign-in is not configured. Use your admin email and password.");
        }
        String address = exchange.getRemoteAddress().getAddress().getHostAddress();
        ensureLoginAllowed(address);
        String credential = required(form, "credential", 8_192);
        String email;
        try {
            email = verifyGoogleCredential(credential);
        } catch (ApiError error) {
            if (error.status == 401) recordLoginFailure(address);
            throw error;
        }
        if (!email.equals(STORE.adminEmail())) {
            recordLoginFailure(address);
            throw new ApiError(401, "Use the Google account registered as the admin email.");
        }
        requireTermsAcceptance(form);
        clearLoginFailures(address);
        createSession(exchange, "true".equals(form.get("rememberMe")));
        respond(exchange, 200, Map.of("ok", true));
    }

    // Require and persist policy acceptance before granting admin access.
    private static void requireTermsAcceptance(Map<String, String> form) {
        if (STORE.needsTermsAcceptance()) {
            if (!"true".equals(form.get("termsAccepted"))) {
                throw new ApiError(400, "Review and accept the Terms of Service and Privacy Policy before signing in.");
            }
            STORE.acceptTerms(Instant.now().toString());
        }
    }

    private static void ensureLoginAllowed(String address) {
        List<Instant> failures = LOGIN_FAILURES.computeIfAbsent(address, key -> new ArrayList<>());
        synchronized (failures) {
            Instant cutoff = Instant.now().minus(15, ChronoUnit.MINUTES);
            failures.removeIf(attempt -> attempt.isBefore(cutoff));
            if (failures.size() >= 8) {
                throw new ApiError(429, "Too many sign-in attempts. Try again in 15 minutes.");
            }
        }
    }

    private static void recordLoginFailure(String address) {
        List<Instant> failures = LOGIN_FAILURES.computeIfAbsent(address, key -> new ArrayList<>());
        synchronized (failures) {
            failures.add(Instant.now());
        }
    }

    private static void clearLoginFailures(String address) {
        List<Instant> failures = LOGIN_FAILURES.get(address);
        if (failures != null) {
            synchronized (failures) {
                failures.clear();
            }
        }
    }

    // Validate employee consent and record attendance through the data store.
    private static void checkIn(HttpExchange exchange, Map<String, String> form) throws IOException {
        if (!"true".equals(form.get("attendanceConsent"))) {
            throw new ApiError(400, "Confirm that the employee has agreed to this attendance record.");
        }
        respond(exchange, 200, STORE.checkIn(
                required(form, "token", 80),
                required(form, "eventId", 40)
        ));
    }

    // Issue and validate short-lived or remembered admin sessions.
    private static void createSession(HttpExchange exchange, boolean rememberMe) {
        String id = randomToken(32);
        long lifetimeSeconds = rememberMe ? REMEMBERED_SESSION_LIFETIME_SECONDS : SESSION_LIFETIME_SECONDS;
        SESSIONS.put(id, Instant.now().plusSeconds(lifetimeSeconds).toEpochMilli());
        exchange.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=" + id + "; Path=/; HttpOnly; SameSite=Strict; Max-Age="
                        + lifetimeSeconds + (SECURE_COOKIE ? "; Secure" : ""));
    }

    private static void expireCookie(HttpExchange exchange) {
        exchange.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"
                        + (SECURE_COOKIE ? "; Secure" : ""));
    }

    private static String sessionId(HttpExchange exchange) {
        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader == null) {
            return null;
        }
        for (String cookie : cookieHeader.split(";")) {
            String[] parts = cookie.trim().split("=", 2);
            if (parts.length == 2 && SESSION_COOKIE.equals(parts[0])) {
                Long expiry = SESSIONS.get(parts[1]);
                if (expiry != null && expiry > System.currentTimeMillis()) {
                    return parts[1];
                }
                SESSIONS.remove(parts[1]);
                return null;
            }
        }
        return null;
    }

    // Reject unsafe cross-origin writes and requests that lack an admin session.
    private static void requireAdmin(HttpExchange exchange) {
        if (sessionId(exchange) == null) {
            throw new ApiError(401, "Admin sign-in is required.");
        }
    }

    private static void checkOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (origin != null && host != null) {
            try {
                if (!host.equalsIgnoreCase(java.net.URI.create(origin).getRawAuthority())) {
                    throw new ApiError(403, "The request origin is not allowed.");
                }
            } catch (IllegalArgumentException error) {
                throw new ApiError(403, "The request origin is not allowed.");
            }
        }
    }

    // Parse bounded form data and validate common user-supplied values.
    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(16_385);
        if (body.length > 16_384) {
            throw new ApiError(413, "Request is too large.");
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.startsWith("application/x-www-form-urlencoded")) {
            throw new ApiError(415, "Expected form-encoded data.");
        }
        Map<String, String> form = new HashMap<>();
        String text = new String(body, StandardCharsets.UTF_8);
        if (text.isEmpty()) {
            return form;
        }
        for (String entry : text.split("&")) {
            String[] pair = entry.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            form.put(key, value);
        }
        return form;
    }

    private static String required(Map<String, String> form, String key, int maxLength) {
        String value = form.getOrDefault(key, "").trim();
        if (value.isEmpty() || value.length() > maxLength) {
            throw new ApiError(400, "Enter a valid " + key + ".");
        }
        return value;
    }

    private static String normalizeEmail(String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 254 || !EMAIL_ADDRESS.matcher(normalized).matches()) {
            throw new ApiError(400, "Enter a valid admin email address.");
        }
        return normalized;
    }

    // Verify Google ID-token signature, audience, issuer, expiry, and verified email.
    private static String verifyGoogleCredential(String credential) {
        String[] parts = credential.split("\\.", -1);
        if (parts.length != 3 || credential.length() > 8_192) {
            throw new ApiError(401, "Google sign-in could not be verified.");
        }
        try {
            String header = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            if (!"RS256".equals(jsonField(header, "alg"))) {
                throw new ApiError(401, "Google sign-in could not be verified.");
            }
            String keyId = jsonField(header, "kid");
            if (keyId == null || keyId.isBlank()) {
                throw new ApiError(401, "Google sign-in could not be verified.");
            }
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(googlePublicKey(keyId));
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(Base64.getUrlDecoder().decode(parts[2]))) {
                throw new ApiError(401, "Google sign-in could not be verified.");
            }

            String issuer = jsonField(claims, "iss");
            String audience = jsonField(claims, "aud");
            String authorizedParty = jsonField(claims, "azp");
            String email = jsonField(claims, "email");
            String emailVerified = jsonField(claims, "email_verified");
            String subject = jsonField(claims, "sub");
            long expiresAt = Long.parseLong(jsonField(claims, "exp"));
            long issuedAt = Long.parseLong(jsonField(claims, "iat"));
            long now = Instant.now().getEpochSecond();
            if (!(("accounts.google.com".equals(issuer) || "https://accounts.google.com".equals(issuer))
                    && GOOGLE_CLIENT_ID.equals(audience)
                    && (authorizedParty == null || GOOGLE_CLIENT_ID.equals(authorizedParty))
                    && "true".equalsIgnoreCase(emailVerified)
                    && subject != null && !subject.isBlank()
                    && email != null && EMAIL_ADDRESS.matcher(email).matches()
                    && expiresAt > now && issuedAt <= now + 60)) {
                throw new ApiError(401, "Use a verified Google account matching the admin email.");
            }
            return email.toLowerCase(Locale.ROOT);
        } catch (ApiError error) {
            throw error;
        } catch (IllegalArgumentException error) {
            throw new ApiError(401, "Google sign-in credential is invalid.");
        } catch (GeneralSecurityException error) {
            throw new ApiError(503, "Google sign-in verification is temporarily unavailable.");
        }
    }

    // Fetch and cache Google's signing keys before checking an ID token.
    private static PublicKey googlePublicKey(String keyId) {
        Map<String, PublicKey> keys = googlePublicKeys(false);
        PublicKey key = keys.get(keyId);
        if (key == null) {
            key = googlePublicKeys(true).get(keyId);
        }
        if (key == null) {
            throw new ApiError(401, "Google sign-in key is not recognized.");
        }
        return key;
    }

    private static synchronized Map<String, PublicKey> googlePublicKeys(boolean refresh) {
        if (!refresh && !GOOGLE_PUBLIC_KEYS.isEmpty() && Instant.now().isBefore(GOOGLE_KEYS_EXPIRY)) {
            return GOOGLE_PUBLIC_KEYS;
        }
        HttpRequest request = HttpRequest.newBuilder(GOOGLE_CERTS_URI)
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            HttpResponse<String> response = GOOGLE_HTTP.send(
                    request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            if (response.statusCode() != 200) {
                throw new ApiError(503, "Google sign-in verification is temporarily unavailable.");
            }
            Map<String, PublicKey> keys = new HashMap<>();
            Matcher objects = JSON_OBJECT.matcher(response.body());
            while (objects.find()) {
                String jwk = objects.group();
                if (!"RSA".equals(jsonField(jwk, "kty"))) continue;
                String id = jsonField(jwk, "kid");
                String modulus = jsonField(jwk, "n");
                String exponent = jsonField(jwk, "e");
                if (id == null || modulus == null || exponent == null) continue;
                RSAPublicKeySpec spec = new RSAPublicKeySpec(
                        new BigInteger(1, Base64.getUrlDecoder().decode(modulus)),
                        new BigInteger(1, Base64.getUrlDecoder().decode(exponent))
                );
                keys.put(id, KeyFactory.getInstance("RSA").generatePublic(spec));
            }
            if (keys.isEmpty()) {
                throw new ApiError(503, "Google sign-in keys could not be loaded.");
            }
            GOOGLE_PUBLIC_KEYS = Map.copyOf(keys);
            GOOGLE_KEYS_EXPIRY = Instant.now().plusSeconds(googleKeysMaxAge(response));
            return GOOGLE_PUBLIC_KEYS;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiError(503, "Google sign-in verification was interrupted.");
        } catch (IOException | GeneralSecurityException | IllegalArgumentException error) {
            throw new ApiError(503, "Google sign-in verification is temporarily unavailable.");
        }
    }

    private static long googleKeysMaxAge(HttpResponse<?> response) {
        String cacheControl = response.headers().firstValue("Cache-Control").orElse("");
        Matcher maxAge = MAX_AGE.matcher(cacheControl);
        if (maxAge.find()) {
            try {
                return Math.max(60, Math.min(86_400, Long.parseLong(maxAge.group(1))));
            } catch (NumberFormatException ignored) {
                return 3_600;
            }
        }
        return 3_600;
    }

    // Read the small JSON fields used when validating Google keys and token claims.
    private static String jsonField(String json, String field) {
        Matcher matcher = JSON_FIELD.matcher(json);
        while (matcher.find()) {
            if (!field.equals(matcher.group(1))) continue;
            return matcher.group(2) == null ? matcher.group(3) : unescapeJson(matcher.group(2));
        }
        return null;
    }

    private static String unescapeJson(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character != '\\') {
                result.append(character);
                continue;
            }
            if (++i >= value.length()) {
                throw new IllegalArgumentException("Invalid JSON escape.");
            }
            switch (value.charAt(i)) {
                case '"', '\\', '/' -> result.append(value.charAt(i));
                case 'b' -> result.append('\b');
                case 'f' -> result.append('\f');
                case 'n' -> result.append('\n');
                case 'r' -> result.append('\r');
                case 't' -> result.append('\t');
                case 'u' -> {
                    if (i + 4 >= value.length()) throw new IllegalArgumentException("Invalid JSON escape.");
                    result.append((char) Integer.parseInt(value.substring(i + 1, i + 5), 16));
                    i += 4;
                }
                default -> throw new IllegalArgumentException("Invalid JSON escape.");
            }
        }
        return result.toString();
    }

    // Serve files from the static directory with MIME types and security headers.
    private static void handleStatic(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (!"GET".equals(exchange.getRequestMethod()) && !"HEAD".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Method not allowed", "text/plain; charset=utf-8");
                return;
            }
            if (path.equals("/")) {
                path = "/index.html";
            }
            Path file = WEB_ROOT.resolve(path.substring(1)).normalize();
            if (!file.startsWith(WEB_ROOT) || !Files.isRegularFile(file)) {
                sendText(exchange, 404, "Not found", "text/plain; charset=utf-8");
                return;
            }
            String type = contentType(file);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data: blob:; "
                            + "style-src 'self' 'unsafe-inline' https://accounts.google.com/gsi/style; "
                            + "script-src 'self' https://accounts.google.com/gsi/client "
                            + "'sha256-z/104bimpjxT2Xk/8VFS1LBUOgfXoMpsxEhUJWXq1pM=' "
                            + "'sha256-eLFrJdpZO9143/nmb4s1K5z34EFt9aeRbJhUacasGQc=' "
                            + "'sha256-Fukhak70wACBnfBm0u+wmxgF+1QJ4jBkQ2j4K+bYXeQ=' "
                            + "'sha256-TUlMQTbCXgMDYEvDAoot2jbbQyC+mKj/qG2N4jID6mo='; "
                            + "connect-src 'self' https://accounts.google.com/gsi/; "
                            + "frame-src https://accounts.google.com/gsi/; base-uri 'none'; "
                            + "frame-ancestors 'none'; form-action 'self'");
            byte[] content = Files.readAllBytes(file);
            exchange.sendResponseHeaders(200, "HEAD".equals(exchange.getRequestMethod()) ? -1 : content.length);
            if (!"HEAD".equals(exchange.getRequestMethod())) {
                exchange.getResponseBody().write(content);
            }
        } catch (Exception error) {
            error.printStackTrace(System.err);
            sendText(exchange, 500, "Could not serve this page.", "text/plain; charset=utf-8");
        } finally {
            exchange.close();
        }
    }

    private static String contentType(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (name.endsWith(".webmanifest")) return "application/manifest+json; charset=utf-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    // Write CSV downloads and JSON/text API responses.
    private static void sendCsv(HttpExchange exchange, String csv) throws IOException {
        byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"attendance.csv\"");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sendText(HttpExchange exchange, int status, String text, String type) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void respond(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = Json.stringify(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    // Shared cryptographic helpers and the persistent HR data store.
    private static String randomToken(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String passwordHash(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PASSWORD_ITERATIONS, 256);
        try {
            byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception error) {
            throw new IllegalStateException("Password hashing is not available.", error);
        } finally {
            spec.clearPassword();
        }
    }

    // Load and save admin, employee, event, and attendance records atomically.
    private static final class Store {
        private final Path file;
        private final Properties data = new Properties();

        Store(Path file) {
            this.file = file;
            try {
                Files.createDirectories(file.getParent());
                if (Files.exists(file)) {
                    try (var input = Files.newInputStream(file)) {
                        data.load(input);
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("Could not open attendance data file: " + file, error);
            }
        }

        synchronized boolean isConfigured() {
            return (data.containsKey("admin.salt") && data.containsKey("admin.hash"))
                    || ("google".equals(data.getProperty("admin.authMethod"))
                    && !data.getProperty("admin.email", "").isBlank());
        }

        synchronized boolean needsTermsAcceptance() {
            return isConfigured() && data.getProperty("admin.termsAcceptedAt", "").isBlank();
        }

        synchronized void acceptTerms(String acceptedAt) {
            if (needsTermsAcceptance()) {
                data.setProperty("admin.termsAcceptedAt", acceptedAt);
                save();
            }
        }

        synchronized boolean configureAdmin(String email, String password, String termsAcceptedAt) {
            if (isConfigured()) {
                return false;
            }
            byte[] salt = new byte[16];
            RANDOM.nextBytes(salt);
            data.setProperty("admin.email", email);
            data.setProperty("admin.salt", Base64.getEncoder().encodeToString(salt));
            data.setProperty("admin.hash", passwordHash(password, salt));
            data.setProperty("admin.termsAcceptedAt", termsAcceptedAt);
            save();
            return true;
        }

        synchronized boolean configureGoogleAdmin(String email, String termsAcceptedAt) {
            if (isConfigured()) {
                return false;
            }
            data.setProperty("admin.email", email);
            data.setProperty("admin.authMethod", "google");
            data.setProperty("admin.termsAcceptedAt", termsAcceptedAt);
            save();
            return true;
        }

        synchronized boolean verifyAdmin(String email, String password) {
            if (!isConfigured() || "google".equals(data.getProperty("admin.authMethod"))) {
                return false;
            }
            byte[] salt = Base64.getDecoder().decode(data.getProperty("admin.salt"));
            byte[] expected = Base64.getDecoder().decode(data.getProperty("admin.hash"));
            byte[] actual = Base64.getDecoder().decode(passwordHash(password, salt));
            if (!java.security.MessageDigest.isEqual(expected, actual)) {
                return false;
            }
            String storedEmail = data.getProperty("admin.email", "");
            if (storedEmail.isBlank()) {
                data.setProperty("admin.email", email);
                save();
                return true;
            }
            return storedEmail.equalsIgnoreCase(email);
        }

        synchronized String adminEmail() {
            return data.getProperty("admin.email", "");
        }

        synchronized List<Map<String, Object>> publicEvents() {
            List<Map<String, Object>> events = new ArrayList<>();
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("event.")) {
                    Map<String, String> event = unpack(data.getProperty(key));
                    if ("true".equals(event.get("active"))) {
                        events.add(Map.of("id", key.substring(6), "name", event.get("name"), "date", event.get("date")));
                    }
                }
            }
            events.sort(Comparator.comparing(event -> String.valueOf(event.get("date"))));
            return events;
        }

        synchronized Map<String, Object> adminData() {
            List<Map<String, String>> employees = new ArrayList<>();
            List<Map<String, String>> events = new ArrayList<>();
            List<Map<String, String>> attendance = new ArrayList<>();
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("employee.")) {
                    Map<String, String> item = unpack(data.getProperty(key));
                    item.put("id", key.substring(9));
                    employees.add(item);
                } else if (key.startsWith("event.")) {
                    Map<String, String> item = unpack(data.getProperty(key));
                    item.put("id", key.substring(6));
                    events.add(item);
                } else if (key.startsWith("attendance.")) {
                    Map<String, String> item = unpack(data.getProperty(key));
                    item.put("id", key.substring(11));
                    attendance.add(item);
                }
            }
            employees.sort(Comparator.comparing(item -> item.get("name"), String.CASE_INSENSITIVE_ORDER));
            events.sort(Comparator.comparing((Map<String, String> item) -> item.get("date")).reversed());
            attendance.sort(Comparator.comparing((Map<String, String> item) -> item.get("time")).reversed());

            Map<String, Map<String, String>> employeeDetails = new HashMap<>();
            Map<String, Map<String, String>> eventDetails = new HashMap<>();
            for (Map<String, String> employee : employees) employeeDetails.put(employee.get("id"), employee);
            for (Map<String, String> event : events) eventDetails.put(event.get("id"), event);
            List<Map<String, Object>> attendanceView = new ArrayList<>();
            for (Map<String, String> item : attendance) {
                Map<String, Object> row = new HashMap<>();
                row.putAll(item);
                Map<String, String> employee = employeeDetails.get(item.get("employeeId"));
                Map<String, String> event = eventDetails.get(item.get("eventId"));
                row.put("employeeName", employee == null ? "Removed employee" : employee.get("name"));
                row.put("employeeNumber", employee == null ? "" : employee.get("employeeNumber"));
                row.put("department", employee == null ? "" : employee.get("department"));
                row.put("eventName", event == null ? "Removed event" : event.get("name"));
                row.put("eventDate", event == null ? "" : event.get("date"));
                attendanceView.add(row);
            }
            return Map.of("employees", employees, "events", events, "attendance", attendanceView);
        }

        synchronized Map<String, String> addEmployee(String name, String number, String department,
                                                     boolean noticeAcknowledged) {
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("employee.") && number.equalsIgnoreCase(unpack(data.getProperty(key)).get("employeeNumber"))) {
                    throw new ApiError(409, "That employee number is already in use.");
                }
            }
            String id = java.util.UUID.randomUUID().toString();
            Map<String, String> employee = new HashMap<>();
            employee.put("name", name);
            employee.put("employeeNumber", number);
            employee.put("department", department);
            employee.put("token", randomToken(24));
            employee.put("noticeAcknowledged", Boolean.toString(noticeAcknowledged));
            data.setProperty("employee." + id, pack(employee));
            save();
            employee.put("id", id);
            return employee;
        }

        synchronized Map<String, String> addEvent(String name, String date) {
            try {
                LocalDate.parse(date);
            } catch (Exception error) {
                throw new ApiError(400, "Choose a valid event date.");
            }
            String id = java.util.UUID.randomUUID().toString();
            Map<String, String> event = new HashMap<>();
            event.put("name", name);
            event.put("date", date);
            event.put("active", "true");
            data.setProperty("event." + id, pack(event));
            save();
            event.put("id", id);
            return event;
        }

        synchronized Map<String, String> toggleEvent(String id) {
            String key = "event." + id;
            String value = data.getProperty(key);
            if (value == null) {
                throw new ApiError(404, "Event not found.");
            }
            Map<String, String> event = unpack(value);
            event.put("active", Boolean.toString(!"true".equals(event.get("active"))));
            data.setProperty(key, pack(event));
            save();
            event.put("id", id);
            return event;
        }

        synchronized Map<String, Object> checkIn(String token, String eventId) {
            String employeeId = null;
            Map<String, String> employee = null;
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("employee.")) {
                    Map<String, String> candidate = unpack(data.getProperty(key));
                    if (java.security.MessageDigest.isEqual(
                            token.getBytes(StandardCharsets.UTF_8),
                            candidate.get("token").getBytes(StandardCharsets.UTF_8))) {
                        employeeId = key.substring(9);
                        employee = candidate;
                        break;
                    }
                }
            }
            if (employee == null) {
                throw new ApiError(404, "This attendance QR is not valid.");
            }
            String eventValue = data.getProperty("event." + eventId);
            if (eventValue == null || !"true".equals(unpack(eventValue).get("active"))) {
                throw new ApiError(404, "This event is not open for attendance.");
            }
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("attendance.")) {
                    Map<String, String> item = unpack(data.getProperty(key));
                    if (employeeId.equals(item.get("employeeId")) && eventId.equals(item.get("eventId"))) {
                        throw new ApiError(409, "Attendance is already recorded for this event.");
                    }
                }
            }
            String attendanceId = java.util.UUID.randomUUID().toString();
            String time = Instant.now().toString();
            Map<String, String> attendance = Map.of(
                    "employeeId", employeeId,
                    "eventId", eventId,
                    "time", time,
                    "consentConfirmed", "true"
            );
            data.setProperty("attendance." + attendanceId, pack(attendance));
            save();
            Map<String, Object> result = new HashMap<>();
            result.put("ok", true);
            result.put("employeeName", employee.get("name"));
            result.put("eventName", unpack(eventValue).get("name"));
            result.put("time", time);
            return result;
        }

        synchronized String attendanceCsv() {
            Map<String, Object> all = adminData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) all.get("attendance");
            StringBuilder csv = new StringBuilder("\uFEFFEmployee name,Employee number,Department,Event,Event date,Check-in time (UTC),Attendance consent confirmed\r\n");
            Map<String, Map<String, String>> employees = new HashMap<>();
            Map<String, Map<String, String>> events = new HashMap<>();
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("employee.")) employees.put(key.substring(9), unpack(data.getProperty(key)));
                if (key.startsWith("event.")) events.put(key.substring(6), unpack(data.getProperty(key)));
            }
            for (Map<String, Object> row : rows) {
                Map<String, String> employee = employees.getOrDefault(String.valueOf(row.get("employeeId")), Map.of());
                Map<String, String> event = events.getOrDefault(String.valueOf(row.get("eventId")), Map.of());
                String consent = row.containsKey("consentConfirmed")
                        ? ("true".equals(row.get("consentConfirmed")) ? "Yes" : "No")
                        : "Not recorded";
                csv.append(csvField(employee.getOrDefault("name", ""))).append(',')
                        .append(csvField(employee.getOrDefault("employeeNumber", ""))).append(',')
                        .append(csvField(employee.getOrDefault("department", ""))).append(',')
                        .append(csvField(event.getOrDefault("name", ""))).append(',')
                        .append(csvField(event.getOrDefault("date", ""))).append(',')
                        .append(csvField(String.valueOf(row.get("time")))).append(',')
                        .append(csvField(consent)).append("\r\n");
            }
            return csv.toString();
        }

        private void save() {
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                try (var output = Files.newOutputStream(temporary)) {
                    data.store(output, "HR attendance application data");
                }
                try {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException error) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException error) {
                throw new IllegalStateException("Could not save attendance data.", error);
            }
        }

        private static String pack(Map<String, String> values) {
            StringBuilder result = new StringBuilder();
            for (Map.Entry<String, String> entry : values.entrySet()) {
                if (!result.isEmpty()) result.append('|');
                result.append(encode(entry.getKey())).append(':').append(encode(entry.getValue()));
            }
            return result.toString();
        }

        private static Map<String, String> unpack(String value) {
            Map<String, String> result = new HashMap<>();
            for (String item : value.split("\\|")) {
                String[] pair = item.split(":", 2);
                if (pair.length == 2) result.put(decode(pair[0]), decode(pair[1]));
            }
            return result;
        }

        private static String encode(String value) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private static String decode(String value) {
            return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
        }

        private static String csvField(String value) {
            if (value.matches("^[\\s]*[=+\\-@].*")) {
                value = "'" + value;
            }
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
    }

    // Carry expected HTTP error codes separately from unexpected server failures.
    private static final class ApiError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        ApiError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // Minimal JSON serializer used by API responses without a third-party library.
    private static final class Json {
        static String stringify(Object value) {
            if (value == null) return "null";
            if (value instanceof String text) return quote(text);
            if (value instanceof Number || value instanceof Boolean) return value.toString();
            if (value instanceof Map<?, ?> map) {
                List<String> entries = new ArrayList<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    entries.add(quote(String.valueOf(entry.getKey())) + ":" + stringify(entry.getValue()));
                }
                return "{" + String.join(",", entries) + "}";
            }
            if (value instanceof Iterable<?> values) {
                List<String> entries = new ArrayList<>();
                for (Object item : values) entries.add(stringify(item));
                return "[" + String.join(",", entries) + "]";
            }
            return quote(value.toString());
        }

        private static String quote(String text) {
            StringBuilder result = new StringBuilder("\"");
            for (int i = 0; i < text.length(); i++) {
                char character = text.charAt(i);
                switch (character) {
                    case '"' -> result.append("\\\"");
                    case '\\' -> result.append("\\\\");
                    case '\b' -> result.append("\\b");
                    case '\f' -> result.append("\\f");
                    case '\n' -> result.append("\\n");
                    case '\r' -> result.append("\\r");
                    case '\t' -> result.append("\\t");
                    default -> {
                        if (character < 0x20) result.append(String.format("\\u%04x", (int) character));
                        else result.append(character);
                    }
                }
            }
            return result.append('"').toString();
        }
    }
}
