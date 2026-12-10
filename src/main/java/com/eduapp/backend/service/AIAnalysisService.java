package com.eduapp.backend.service;

import com.eduapp.backend.model.StudentPaperAttempt;
import com.eduapp.backend.model.AIAnalysis;
import com.eduapp.backend.repository.AIAnalysisRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Async;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.auth.oauth2.GoogleCredentials;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates AI marking of a submitted attempt. NFR-TXN-1: this method is {@code @Async} but
 * NOT {@code @Transactional} — the slow Gemini call runs OUTSIDE any DB transaction. The two
 * transactional touches (load prompt, persist result) are delegated to
 * {@link MarkingPersistenceService} (a separate bean, so the proxy actually starts the
 * transactions and connections are never pinned across the network call).
 *
 * <p>SCALE-MARK-1: the Gemini call is wrapped in {@link AiCallGuard} (bulkhead + circuit breaker).
 * NFR-PARTIAL-1: the response is parsed defensively; partial/malformed output becomes a retryable
 * error instead of a silently-wrong score.
 */
@Service
public class AIAnalysisService {

    private static final Logger logger = LoggerFactory.getLogger(AIAnalysisService.class);

    @Value("${gemini.model:gemini-2.5-flash}")
    private String model;

    @Value("${gcp.project-id:}")
    private String gcpProjectId;

    @Value("${gcp.location:asia-south1}")
    private String gcpLocation;

    // Test/dev only: points marking at a stand-in for Vertex AI (e.g. a local fake) instead of
    // https://<location>-aiplatform.googleapis.com. Empty (the default) means the real Vertex endpoint.
    @Value("${gemini.base-url:}")
    private String geminiBaseUrl;

    @Value("${marking.max-output-tokens:8192}")
    private int maxOutputTokens;

    @Value("${marking.batch-size:10}")
    private int batchSize;

    @Value("${marking.transient-retries:2}")
    private int transientRetries;

    @Value("${marking.retry-backoff-ms:1500}")
    private long retryBackoffMs;

    @Value("${gcp.credentials-path:}")
    private String gcpCredentialsPath;

    private final AIAnalysisRepository aiAnalysisRepository;
    private final MarkingPersistenceService persistence;
    private final AiCallGuard aiCallGuard;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    public AIAnalysisService(AIAnalysisRepository aiAnalysisRepository,
            MarkingPersistenceService persistence,
            AiCallGuard aiCallGuard) {
        this.aiAnalysisRepository = aiAnalysisRepository;
        this.persistence = persistence;
        this.aiCallGuard = aiCallGuard;
        // WP-A0.6: bound the marking HTTP call so it fails fast instead of holding a thread forever.
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(java.time.Duration.ofSeconds(10));
        factory.setReadTimeout(java.time.Duration.ofSeconds(60));
        this.restTemplate = new RestTemplate(factory);
        this.objectMapper = new ObjectMapper();
    }

    @Async
    public void analyzeAttempt(StudentPaperAttempt attempt) {
        Long attemptId = attempt.getId();
        logger.info("Starting AI analysis for attempt ID: {}", attemptId);
        try {
            // Checkpointed marking: each batch is persisted as soon as it returns, so a failure part-way
            // (or a restart) resumes with ONLY the still-unmarked questions — no tokens are re-spent on
            // work already done. Batches are bounded so one huge paper cannot become one huge call.
            int guard = 0;
            while (guard++ < 50) {
                // 1) short read txn — render the prompt for the next unmarked batch (null when none left)
                String prompt = persistence.buildPromptForAttempt(attemptId, Math.max(1, batchSize));
                if (prompt == null) {
                    break;
                }
                // 2) slow external call — OUTSIDE any DB transaction, guarded + retried on transient faults
                MarkingResult result = markPrompt(prompt);
                // 3) short write txn — save whatever valid marks came back (checkpoint)
                int before = persistence.unmarkedCount(attemptId);
                int remaining = persistence.persistBatch(attemptId, result);
                if (remaining >= before) {
                    // The model returned nothing usable for this batch: stop instead of looping/spending.
                    throw new IllegalStateException("AI returned no usable marks for the remaining questions — will retry");
                }
            }
            int left = persistence.unmarkedCount(attemptId);
            if (left > 0) {
                throw new IllegalStateException(left + " question(s) still unmarked — marking will resume from here");
            }
            // 4) overall feedback: tiny follow-up call (marks + short feedback only); failure is not fatal.
            String overall = null;
            try {
                overall = overallFeedback(persistence.buildOverallPrompt(attemptId));
            } catch (Exception e) {
                logger.warn("Overall feedback unavailable for attempt {} ({}); using a generated summary", attemptId, e.toString());
            }
            persistence.finalizeMarking(attemptId, overall);
            logger.info("AI analysis completed and saved for attempt ID: {}", attemptId);
        } catch (Exception e) {
            logger.error("Error during AI analysis for attempt ID: {}", attemptId, e);
            persistence.recordError(attemptId, toUserFacingError(e));
        }
    }

    /** Is this failure worth an immediate in-process retry (provider hiccup) rather than a deferred one? */
    static boolean isTransient(Throwable e) {
        return e instanceof org.springframework.web.client.HttpServerErrorException
                || e instanceof org.springframework.web.client.ResourceAccessException
                || e instanceof org.springframework.web.client.HttpClientErrorException.TooManyRequests;
    }

    /** Guarded model call with a short exponential back-off for transient provider faults (5xx / 429 / timeouts). */
    private String callWithRetry(String prompt) throws Exception {
        int attempt = 0;
        while (true) {
            try {
                return aiCallGuard.execute(() -> callGeminiApi(prompt));
            } catch (RuntimeException e) {
                if (!isTransient(e) || attempt >= transientRetries) {
                    throw e;
                }
                long wait = retryBackoffMs * (1L << attempt) + (long) (Math.random() * 250);
                logger.warn("Transient AI failure ({}); retry {}/{} in {}ms", e.getClass().getSimpleName(),
                        attempt + 1, transientRetries, wait);
                attempt++;
                Thread.sleep(wait);
            }
        }
    }

    /**
     * Runs one marking prompt through the guarded model call and parses the result. Shared by the
     * school-tier marking path; the caller owns persistence (and must not hold a DB transaction).
     */
    MarkingResult markPrompt(String prompt) throws Exception {
        String json = callWithRetry(prompt);
        json = sanitizeControlCharacters(json);
        json = sanitizeJsonForLatex(json);
        return parseMarkingResult(json, objectMapper);
    }

    /** Overall-feedback follow-up: returns the sanitised text, or null if the model gave none. */
    String overallFeedback(String prompt) throws Exception {
        String json = callWithRetry(prompt);
        json = sanitizeControlCharacters(json);
        json = sanitizeJsonForLatex(json);
        JsonNode node = objectMapper.readTree(json).path("overallFeedback");
        return node.isTextual() ? AiInputGuard.cleanFeedback(node.asText(), AiInputGuard.MAX_OVERALL_CHARS) : null;
    }

    static String toUserFacingError(Exception e) {
        if (e instanceof org.springframework.web.client.HttpClientErrorException.TooManyRequests) {
            return "AI Service busy (Rate Limit Exceeded). Please retry in a few moments.";
        }
        if (e instanceof AiUnavailableException) {
            return "AI Service is temporarily busy. We'll retry your marking automatically.";
        }
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? "AI analysis failed. Please retry." : msg;
    }

    /**
     * SEC-3: clamp an AI-returned mark into [0, maxMarks]. The student answer is untrusted input
     * that reaches the prompt, so the model's number is never trusted directly.
     */
    static int clampMarks(int rawMarks, int maxMarks) {
        int safeMax = Math.max(0, maxMarks);
        return Math.max(0, Math.min(rawMarks, safeMax));
    }

    /**
     * Real models often return ids and marks as JSON strings ("412", "2") or decimals (1.5). Accept a
     * number, or a string holding one; anything else is null (entry dropped, question stays unmarked).
     */
    static Long lenientLong(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return null;
        if (n.isNumber()) return n.canConvertToLong() ? Long.valueOf(n.asLong()) : null;
        if (n.isTextual()) {
            try {
                return new java.math.BigDecimal(n.asText().trim()).longValue();
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * NFR-PARTIAL-1: parse the (already sanitized) marking JSON defensively. Only entries with a
     * valid numeric {@code questionId} AND {@code marksAwarded} are retained; malformed entries are
     * dropped (logged) so {@code persistMarking} detects incomplete coverage and retries instead of
     * NPE-ing or under-counting. Throws if the payload is not parseable JSON (also retryable).
     */
    static MarkingResult parseMarkingResult(String json, ObjectMapper mapper) throws IOException {
        JsonNode root = mapper.readTree(json); // throws on non-JSON

        Map<Long, MarkingResult.QuestionMark> byQuestion = new LinkedHashMap<>();
        JsonNode questions = root.path("questions");
        if (questions.isArray()) {
            for (JsonNode q : questions) {
                JsonNode idNode = q.path("questionId");
                JsonNode marksNode = q.path("marksAwarded");
                Long qIdBoxed = lenientLong(idNode);
                Long marksBoxed = lenientLong(marksNode);
                if (qIdBoxed == null || marksBoxed == null || marksBoxed > Integer.MAX_VALUE) {
                    logger.warn("Skipping malformed marking entry (questionId/marksAwarded missing or non-numeric): {}", q);
                    continue;
                }
                long qId = qIdBoxed;
                int rawMarks = marksBoxed.intValue();
                String feedback = q.path("feedback").asText("");
                byQuestion.put(qId, new MarkingResult.QuestionMark(qId, rawMarks, feedback));
            }
        } else {
            logger.warn("Marking response has no 'questions' array");
        }

        String overallFeedback = root.path("overallFeedback").isTextual()
                ? root.get("overallFeedback").asText() : null;
        Integer aiTotalMarks = root.path("totalMarks").canConvertToInt()
                ? root.get("totalMarks").asInt() : null;

        return new MarkingResult(byQuestion, overallFeedback, aiTotalMarks);
    }

    private String getAccessToken() throws IOException {
        GoogleCredentials credentials;
        if (gcpCredentialsPath != null && !gcpCredentialsPath.isEmpty()
                && !gcpCredentialsPath.equals("/path/to/your/service-account-key.json")) {
            credentials = GoogleCredentials.fromStream(new FileInputStream(gcpCredentialsPath))
                    .createScoped(Collections.singletonList("https://www.googleapis.com/auth/cloud-platform"));
        } else {
            credentials = GoogleCredentials.getApplicationDefault()
                    .createScoped(Collections.singletonList("https://www.googleapis.com/auth/cloud-platform"));
        }
        credentials.refreshIfExpired();
        return credentials.getAccessToken().getTokenValue();
    }

    /** The "global" location has no region prefix in its host name. */
    static String vertexHost(String location) {
        return "global".equals(location) ? "https://aiplatform.googleapis.com"
                : String.format("https://%s-aiplatform.googleapis.com", location);
    }

    /**
     * Calls Vertex AI. Runs under {@link AiCallGuard} (see {@link #analyzeAttempt}). Wraps checked
     * exceptions in a RuntimeException so the guard's failure accounting (and the breaker) sees them.
     */
    private String callGeminiApi(String prompt) {
        if (gcpProjectId == null || gcpProjectId.isEmpty() || gcpProjectId.equals("YOUR_GCP_PROJECT_ID")) {
            logger.warn("GCP Project ID is not configured. Skipping actual API call.");
            throw new IllegalStateException("AI Analysis failed: GCP Project ID not configured.");
        }

        boolean overridden = geminiBaseUrl != null && !geminiBaseUrl.isBlank();
        String base = overridden ? geminiBaseUrl.replaceAll("/+$", "")
                : vertexHost(gcpLocation);
        if (overridden) {
            logger.warn("gemini.base-url is set: marking calls go to {} instead of Vertex AI (test/dev only)", base);
        }
        String url = String.format("%s/v1/projects/%s/locations/%s/publishers/google/models/%s:generateContent",
                base, gcpProjectId, gcpLocation, model);
        logger.info("Calling Vertex AI with model: {} in {}", model, gcpLocation);

        Map<String, Object> content = new HashMap<>();
        content.put("role", "user");
        Map<String, Object> part = new HashMap<>();
        part.put("text", prompt);
        content.put("parts", List.of(part));

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("contents", List.of(content));
        // Deterministic, JSON-only, bounded output: cuts cost, makes marking reproducible and gives a
        // runaway/jailbroken response no room to grow (OWASP LLM10).
        Map<String, Object> generationConfig = new HashMap<>();
        generationConfig.put("temperature", 0);
        generationConfig.put("maxOutputTokens", maxOutputTokens);
        generationConfig.put("responseMimeType", "application/json");
        requestBody.put("generationConfig", generationConfig);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (!overridden) {
            try {
                headers.setBearerAuth(getAccessToken());
            } catch (IOException e) {
                throw new RuntimeException("Failed to obtain Vertex AI access token", e);
            }
        }

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<String> response = restTemplate.postForEntity(url, entity, String.class);

        if (!response.getStatusCode().is2xxSuccessful()) {
            logger.error("Vertex AI call failed with status: {}", response.getStatusCode());
            throw new RuntimeException("Vertex AI call failed with status: " + response.getStatusCode());
        }

        logger.info("Vertex AI call successful");
        try {
            JsonNode rootNode = objectMapper.readTree(response.getBody());
            if (rootNode.has("usageMetadata")) {
                JsonNode usage = rootNode.get("usageMetadata");
                int promptTokens = usage.has("promptTokenCount") ? usage.get("promptTokenCount").asInt() : 0;
                int candidateTokens = usage.has("candidatesTokenCount") ? usage.get("candidatesTokenCount").asInt() : 0;
                int thoughtTokens = usage.path("thoughtsTokenCount").asInt(0); // billed as output
                logger.info("[TOKEN USAGE] AI Analysis | Prompt: {} | Response: {} | Thinking: {} | Total: {} tokens",
                        promptTokens, candidateTokens, thoughtTokens, promptTokens + candidateTokens + thoughtTokens);
            }

            JsonNode candidate = rootNode.path("candidates").path(0);
            String finishReason = candidate.path("finishReason").asText("");
            if (!finishReason.isEmpty() && !"STOP".equals(finishReason)) {
                logger.warn("Vertex AI finished early: {} (maxOutputTokens={})", finishReason, maxOutputTokens);
            }
            // The answer may arrive in several parts; skip any "thought" parts.
            StringBuilder text = new StringBuilder();
            for (JsonNode replyPart : candidate.path("content").path("parts")) {
                if (!replyPart.path("thought").asBoolean(false)) {
                    text.append(replyPart.path("text").asText(""));
                }
            }
            String aiResponse = text.toString();
            if (!aiResponse.isEmpty()) {
                aiResponse = aiResponse.trim();
                if (aiResponse.startsWith("```json")) {
                    aiResponse = aiResponse.substring(7);
                } else if (aiResponse.startsWith("```")) {
                    aiResponse = aiResponse.substring(3);
                }
                if (aiResponse.endsWith("```")) {
                    aiResponse = aiResponse.substring(0, aiResponse.length() - 3);
                }
                aiResponse = aiResponse.trim();
            }
            return aiResponse;
        } catch (IOException e) {
            throw new RuntimeException("Failed to read Vertex AI response", e);
        }
    }

    // ---- AIAnalysis CRUD helpers (used by AIAnalysisController) ----

    public org.springframework.data.domain.Page<AIAnalysis> findAll(
            org.springframework.data.domain.Pageable pageable) {
        return aiAnalysisRepository.findAll(pageable);
    }

    public Optional<AIAnalysis> findById(Long id) {
        return aiAnalysisRepository.findById(id);
    }

    public AIAnalysis save(AIAnalysis analysis) {
        return aiAnalysisRepository.save(analysis);
    }

    public void deleteById(Long id) {
        aiAnalysisRepository.deleteById(id);
    }

    public boolean existsById(Long id) {
        return aiAnalysisRepository.existsById(id);
    }

    /**
     * Sanitize LaTeX-style backslashes the model sometimes emits ({@code \frac}, {@code \left}…),
     * which are invalid JSON escapes. Escapes them so the JSON parses.
     */
    private String sanitizeJsonForLatex(String json) {
        if (json == null)
            return null;

        StringBuilder result = new StringBuilder();
        int i = 0;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '/') {
                    result.append(c);
                    result.append(next);
                    i += 2;
                    continue;
                } else if (next == 'u' && i + 5 < json.length()) {
                    String hex = json.substring(i + 2, Math.min(i + 6, json.length()));
                    if (hex.matches("[0-9a-fA-F]{4}")) {
                        result.append(json.substring(i, i + 6));
                        i += 6;
                        continue;
                    }
                }
                if (next == 'n' || next == 'r' || next == 't' || next == 'b' || next == 'f') {
                    if (i + 2 < json.length() && Character.isLetter(json.charAt(i + 2))) {
                        result.append("\\\\");
                        i++;
                        continue;
                    } else {
                        result.append(c);
                        result.append(next);
                        i += 2;
                        continue;
                    }
                }
                if (Character.isLetter(next)) {
                    result.append("\\\\");
                    i++;
                    continue;
                }
                result.append("\\\\");
                result.append(next);
                i += 2;
            } else {
                result.append(c);
                i++;
            }
        }

        String sanitized = result.toString();
        if (!sanitized.equals(json)) {
            logger.info("Sanitized JSON: escaped LaTeX-style backslashes ({} chars added)",
                    (sanitized.length() - json.length()));
        }
        return sanitized;
    }

    /**
     * Escape raw control characters the model sometimes emits inside JSON string values (illegal
     * in JSON — must be escaped).
     */
    private String sanitizeControlCharacters(String json) {
        if (json == null)
            return null;

        StringBuilder result = new StringBuilder();
        boolean insideString = false;
        boolean escaped = false;

        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);

            if (escaped) {
                result.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && insideString) {
                result.append(c);
                escaped = true;
                continue;
            }
            if (c == '"') {
                insideString = !insideString;
                result.append(c);
                continue;
            }
            if (insideString && c < 0x20) {
                switch (c) {
                    case '\n':
                        result.append("\\n");
                        break;
                    case '\r':
                        result.append("\\r");
                        break;
                    case '\t':
                        result.append("\\t");
                        break;
                    default:
                        result.append(" ");
                        break;
                }
            } else {
                result.append(c);
            }
        }

        String sanitized = result.toString();
        if (!sanitized.equals(json)) {
            logger.info("Sanitized JSON: escaped {} raw control characters",
                    (sanitized.length() - json.length()));
        }
        return sanitized;
    }
}
