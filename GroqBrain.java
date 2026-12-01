package com.soulfamiliar;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GroqBrain {
    private static final GroqBrain INSTANCE = new GroqBrain();
    private static final Gson GSON = new Gson();
    private static final Pattern ACTION_TAG_PATTERN = Pattern.compile("\\[(ACTION:[A-Z_]+)\\]", Pattern.CASE_INSENSITIVE);

    private static final String LOCAL_BRAIN_URL = "http://127.0.0.1:8765/api/chat";
    private static final long LOCAL_BRAIN_RETRY_COOLDOWN_MS = 30_000L;

    private final HttpClient localBrainClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1200))
            .build();

    private final AtomicBoolean requestInFlight = new AtomicBoolean(false);
    private volatile String lastWorkingModel = FamiliarConfig.DEFAULT_PRIMARY_MODEL;
    private volatile String lastStatusInfo = "Ожидание первого запроса";
    private volatile boolean warnedAboutFailure = false;
    private volatile long rateLimitedUntilMs = 0L;
    private volatile long localBrainRetryAfterMs = 0L;

    private String cachedProxySpec = null;
    private HttpClient cachedClient = null;

    private GroqBrain() {}

    public static GroqBrain getInstance() {
        return INSTANCE;
    }

    public boolean isBusy() {
        return requestInFlight.get();
    }

    public String getLastWorkingModel() {
        return lastWorkingModel;
    }

    public String getLastStatusInfo() {
        return lastStatusInfo;
    }

    public void resetFailureWarning() {
        this.warnedAboutFailure = false;
        this.rateLimitedUntilMs = 0L;
        this.localBrainRetryAfterMs = 0L;
    }

    private synchronized HttpClient getClientForConfig(FamiliarConfig cfg) {
        String proxySpec = cfg.getProxyAddress();
        if (cachedClient != null && proxySpec.equals(cachedProxySpec)) {
            return cachedClient;
        }
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6));

        if (proxySpec != null && !proxySpec.isBlank() && !proxySpec.equalsIgnoreCase("off") && !proxySpec.equalsIgnoreCase("выкл")) {
            String[] parts = proxySpec.split(":");
            if (parts.length == 2) {
                try {
                    String host = parts[0].trim();
                    int port = Integer.parseInt(parts[1].trim());
                    builder.proxy(ProxySelector.of(new InetSocketAddress(host, port)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        cachedProxySpec = proxySpec;
        cachedClient = builder.build();
        return cachedClient;
    }

    public record AiReply(String text, String gestureTag, String actionTag) {}

    public void testConnectionAsync(Minecraft client) {
        FamiliarConfig cfg = FamiliarConfig.getInstance();
        this.localBrainRetryAfterMs = 0L;
        FamiliarManager.notifyPlayer(client, "Проверяю связь с внешним Мозгом и нейросетью...", ChatFormatting.GRAY);

        CompletableFuture.supplyAsync(() -> {
            String localAns = callLocalBrainRaw(
                    "Игнис",
                    "Озорной",
                    "",
                    "",
                    "",
                    "Скажи одной короткой фразой, что связь с внешним Мозгом установлена."
            );
            if (localAns != null && !localAns.isBlank()) {
                this.lastWorkingModel = "SoulFamiliar Brain (127.0.0.1:8765)";
                this.lastStatusInfo = "OK (внешний Мозг Акта 3)";
                return localAns;
            }
            if (!cfg.hasActiveAi()) {
                this.lastStatusInfo = "Внешний Мозг выключен, а ключ Groq в моде не задан (.f ключ gsk_...)";
                return null;
            }
            String sys = "Ты дух-фамильяр. Ответь одной короткой фразой на русском, обращаясь к хозяину «Повелитель».";
            String usr = "Скажи, что эфирная связь успешно установлена.";
            return executeWithCascade(cfg, sys, usr);
        }).whenComplete((ans, err) -> {
            if (client == null) return;
            client.execute(() -> {
                if (ans != null && !ans.isBlank()) {
                    FamiliarManager.notifyPlayer(client, "УСПЕХ! [" + lastWorkingModel + "] ответил: «" + ans + "»", ChatFormatting.GREEN);
                } else {
                    FamiliarManager.notifyPlayer(client, "ОШИБКА СВЯЗИ: " + lastStatusInfo, ChatFormatting.RED);
                }
            });
        });
    }

    public void askFamiliarAsync(
            Minecraft client,
            Familiar speaker,
            List<Familiar> allFamiliars,
            String worldContext,
            String chatTranscript,
            String triggerInstruction,
            Consumer<AiReply> onSuccess,
            Runnable onFallback
    ) {
        FamiliarConfig cfg = FamiliarConfig.getInstance();
        boolean canTryLocal = System.currentTimeMillis() >= localBrainRetryAfterMs;
        boolean canTryDirect = cfg.hasActiveAi()
                && (System.currentTimeMillis() >= rateLimitedUntilMs || !cfg.getBackupApiUrl().isBlank());

        if (!canTryLocal && !canTryDirect) {
            onFallback.run();
            return;
        }

        if (!requestInFlight.compareAndSet(false, true)) {
            return;
        }

        final String companionsLine = buildCompanionsLine(speaker, allFamiliars);
        final String systemPrompt = buildSystemPrompt(speaker, allFamiliars);
        final String userPrompt = buildUserPrompt(worldContext, chatTranscript, triggerInstruction);

        CompletableFuture.supplyAsync(() -> {
            if (canTryLocal) {
                String localReply = callLocalBrainRaw(
                        speaker.getName(),
                        speaker.getMood().getRussianLabel(),
                        companionsLine,
                        worldContext,
                        chatTranscript,
                        triggerInstruction
                );
                if (localReply != null && !localReply.isBlank()) {
                    this.lastWorkingModel = "SoulFamiliar Brain (127.0.0.1:8765)";
                    this.lastStatusInfo = "OK (внешний Мозг Акта 3)";
                    return localReply;
                }
                this.localBrainRetryAfterMs = System.currentTimeMillis() + LOCAL_BRAIN_RETRY_COOLDOWN_MS;
            }

            if (canTryDirect) {
                return executeWithCascade(cfg, systemPrompt, userPrompt);
            }
            return null;
        }).whenComplete((rawContent, throwable) -> {
            requestInFlight.set(false);
            if (client == null) return;
            client.execute(() -> {
                if (throwable != null || rawContent == null || rawContent.isBlank()) {
                    if (!warnedAboutFailure && cfg.hasActiveAi()) {
                        warnedAboutFailure = true;
                        FamiliarManager.notifyPlayer(client,
                                "Нейросеть не ответила (" + lastStatusInfo + "). Проверь .f тест ии",
                                ChatFormatting.YELLOW);
                    }
                    onFallback.run();
                } else {
                    AiReply parsed = parseReplyAndTags(rawContent);
                    if (parsed.text().isBlank()) {
                        onFallback.run();
                    } else {
                        onSuccess.accept(parsed);
                    }
                }
            });
        });
    }

    private String callLocalBrainRaw(
            String familiarName,
            String moodLabel,
            String companionsLine,
            String worldContext,
            String chatTranscript,
            String triggerInstruction
    ) {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("familiar_name", familiarName != null ? familiarName : "Игнис");
            root.addProperty("mood", moodLabel != null ? moodLabel : "Озорной");
            root.addProperty("sender", "Повелитель");
            root.addProperty("message", triggerInstruction != null ? triggerInstruction : "");
            root.addProperty("world_context", worldContext != null ? worldContext : "");
            root.addProperty("chat_transcript", chatTranscript != null ? chatTranscript : "");
            root.addProperty("companions", companionsLine != null ? companionsLine : "");
            root.addProperty("from_game", true);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(LOCAL_BRAIN_URL))
                    .timeout(Duration.ofSeconds(18))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(root)))
                    .build();

            HttpResponse<String> response = localBrainClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return null;
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonElement replyEl = json.get("reply");
            if (replyEl == null || replyEl.isJsonNull()) {
                return null;
            }
            String raw = replyEl.getAsString().trim();
            raw = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
            return raw.isBlank() ? null : raw;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String executeWithCascade(FamiliarConfig cfg, String systemPrompt, String userPrompt) {
        HttpClient httpClient = getClientForConfig(cfg);
        String latestError = "Неизвестная ошибка";

        if (!cfg.getApiUrl().isBlank() && (!cfg.getApiKey().isBlank() || isLocalEndpoint(cfg.getApiUrl()))) {
            List<String> models = new ArrayList<>(cfg.getModelCascade());
            boolean sawModelError = false;
            boolean sawRateLimit = false;

            for (String model : models) {
                CallOutcome outcome = callChatCompletions(httpClient, cfg.getApiUrl(), cfg.getApiKey(), model, systemPrompt, userPrompt);
                if (outcome.text != null && !outcome.text.isBlank()) {
                    this.lastWorkingModel = model;
                    this.lastStatusInfo = "OK (HTTP 200, модель: " + model + ")";
                    return outcome.text;
                }
                latestError = outcome.errorReason;
                if (outcome.statusCode == 429) sawRateLimit = true;
                if (outcome.statusCode == 400 || outcome.statusCode == 404) sawModelError = true;
                if (outcome.statusCode == 401 || outcome.statusCode == 403 || outcome.statusCode == -1) {
                    break;
                }
            }

            if (sawModelError) {
                List<String> discovered = discoverAvailableModels(httpClient, cfg.getApiUrl(), cfg.getApiKey());
                for (String liveModel : discovered) {
                    if (models.contains(liveModel)) continue;
                    CallOutcome outcome = callChatCompletions(httpClient, cfg.getApiUrl(), cfg.getApiKey(), liveModel, systemPrompt, userPrompt);
                    if (outcome.text != null && !outcome.text.isBlank()) {
                        this.lastWorkingModel = liveModel;
                        this.lastStatusInfo = "OK (автовыбор модели: " + liveModel + ")";
                        cfg.setPrimaryModel(liveModel);
                        return outcome.text;
                    }
                    latestError = outcome.errorReason;
                }
            }

            if (sawRateLimit) {
                this.rateLimitedUntilMs = System.currentTimeMillis() + 15_000L;
            }
        }

        if (!cfg.getBackupApiUrl().isBlank()) {
            String backupModel = cfg.getBackupModel().isBlank() ? "llama3.2" : cfg.getBackupModel();
            CallOutcome outcome = callChatCompletions(httpClient, cfg.getBackupApiUrl(), cfg.getBackupApiKey(), backupModel, systemPrompt, userPrompt);
            if (outcome.text != null && !outcome.text.isBlank()) {
                this.lastWorkingModel = backupModel + " (резерв)";
                this.lastStatusInfo = "OK (резервный сервер)";
                return outcome.text;
            }
            latestError = outcome.errorReason;
        }

        this.lastStatusInfo = latestError;
        return null;
    }

    private record CallOutcome(String text, int statusCode, String errorReason) {}

    private CallOutcome callChatCompletions(HttpClient httpClient, String url, String apiKey, String model, String systemPrompt, String userPrompt) {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("model", model);
            root.addProperty("temperature", 0.88);
            root.addProperty("max_tokens", 200);

            JsonArray messages = new JsonArray();
            JsonObject sysMsg = new JsonObject();
            sysMsg.addProperty("role", "system");
            sysMsg.addProperty("content", systemPrompt);
            messages.add(sysMsg);

            JsonObject usrMsg = new JsonObject();
            usrMsg.addProperty("role", "user");
            usrMsg.addProperty("content", userPrompt);
            messages.add(usrMsg);

            root.add("messages", messages);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", "Mozilla/5.0 SoulFamiliarMod/1.6.0")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(root)));

            if (apiKey != null && !apiKey.isBlank() && !apiKey.equalsIgnoreCase("none")) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }

            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code == 401) {
                return new CallOutcome(null, code, "HTTP 401 — неверный API-ключ");
            }
            if (code == 403) {
                return new CallOutcome(null, code, "HTTP 403 — доступ заблокирован (нужен прокси/VPN или смена провайдера)");
            }
            if (code == 429) {
                return new CallOutcome(null, code, "HTTP 429 — временный лимит запросов");
            }
            if (code < 200 || code >= 300) {
                String snippet = response.body() != null ? response.body().replaceAll("\\s+", " ") : "";
                if (snippet.length() > 90) snippet = snippet.substring(0, 90);
                return new CallOutcome(null, code, "HTTP " + code + " (" + model + "): " + snippet);
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonArray choices = json.getAsJsonArray("choices");
            if (choices == null || choices.isEmpty()) {
                return new CallOutcome(null, code, "Пустой ответ от модели");
            }

            JsonObject firstChoice = choices.get(0).getAsJsonObject();
            JsonObject messageObj = firstChoice.getAsJsonObject("message");
            if (messageObj == null) {
                return new CallOutcome(null, code, "Нет поля message в ответе");
            }

            JsonElement contentEl = messageObj.get("content");
            if (contentEl == null || contentEl.isJsonNull()) {
                return new CallOutcome(null, code, "Пустой текст в ответе");
            }

            String raw = contentEl.getAsString().trim();
            raw = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
            return new CallOutcome(raw, code, "OK");
        } catch (Exception e) {
            String msg = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            return new CallOutcome(null, -1, msg);
        }
    }

    private List<String> discoverAvailableModels(HttpClient httpClient, String chatUrl, String apiKey) {
        List<String> found = new ArrayList<>();
        try {
            String modelsUrl = chatUrl.replace("/chat/completions", "/models");
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(modelsUrl))
                    .timeout(Duration.ofSeconds(6))
                    .header("Accept", "application/json")
                    .header("User-Agent", "Mozilla/5.0 SoulFamiliarMod/1.6.0")
                    .GET();
            if (apiKey != null && !apiKey.isBlank() && !apiKey.equalsIgnoreCase("none")) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
                JsonArray data = json.getAsJsonArray("data");
                if (data != null) {
                    for (JsonElement el : data) {
                        JsonObject obj = el.getAsJsonObject();
                        if (obj.has("id")) {
                            String id = obj.get("id").getAsString();
                            String low = id.toLowerCase(Locale.ROOT);
                            if (!low.contains("whisper") && !low.contains("tts") && !low.contains("guard") && !low.contains("embed")) {
                                found.add(id);
                                if (found.size() >= 4) break;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return found;
    }

    private static boolean isLocalEndpoint(String url) {
        return url.contains("localhost") || url.contains("127.0.0.1");
    }

    private static String buildCompanionsLine(Familiar speaker, List<Familiar> allFamiliars) {
        StringBuilder companions = new StringBuilder();
        for (Familiar f : allFamiliars) {
            if (f != speaker) {
                if (!companions.isEmpty()) companions.append(", ");
                companions.append(f.getName()).append(" (настроение: ").append(f.getMood().getRussianLabel()).append(")");
            }
        }
        return companions.isEmpty()
                ? "Ты единственный призванный дух в свите."
                : "Другие духи в свите: " + companions + ". Вы связаны незримой эфирной нитью душ.";
    }

    private static String buildSystemPrompt(Familiar speaker, List<Familiar> allFamiliars) {
        String companionsLine = buildCompanionsLine(speaker, allFamiliars);

        return "Ты — бессмертный дух-фамильяр по имени " + speaker.getName() + " в мире Minecraft (стилистика тёмного фэнтези и D&D). "
                + "Твоё текущее настроение: " + speaker.getMood().getRussianLabel() + ".\n"
                + companionsLine + "\n"
                + "ПРАВИЛА ОТВЕТА:\n"
                + "1. Отвечай ТОЛЬКО на русском языке, живо, остроумно и выразительно (1–2 предложения, до 230 символов).\n"
                + "2. Всегда обращайся к своему хозяину с почтением и уважением: «Повелитель», «Господин», «мой господин» или «Владыка».\n"
                + "3. Сохраняй лёгкий аристократический сарказм по отношению к другим игрокам, мобам и опасности, но к Повелителю будь предан.\n"
                + "4. НИКОГДА не ломай четвёртую стену: не упоминай нейросети, ИИ, код, токены, API, баги или «коллективный разум» как термин — говори об «эфире», «нити душ», «тенях».\n"
                + "5. По желанию можешь поставить в самом начале ответа ОДИН тег жеста: [NOD], [SHAKE], [BOW], [THINK], [DRAMA], [APPLAUD], [THREATEN], [DANCE].\n"
                + "6. Если Повелитель просит тебя о действии/перемещении/поведении из контекста речи, можешь добавить ОДИН тег намерения: "
                + "[ACTION:ROAM] (пойти побродить/осмотреть окружение), [ACTION:GUARD] (встать на стражу/присматривать), "
                + "[ACTION:FOLLOW] (держаться рядом/следовать), [ACTION:STAY] (остановиться/побыть на месте), "
                + "[ACTION:THINK] (задуматься), [ACTION:KNEEL] (преклонить колено), [ACTION:MEDITATE] (медитировать), [ACTION:DANCE] (потанцевать).\n"
                + "7. Не заключай ответ в кавычки — они добавятся автоматически.";
    }

    private static String buildUserPrompt(String worldContext, String chatTranscript, String triggerInstruction) {
        StringBuilder sb = new StringBuilder();
        sb.append("ОБСТАНОВКА ВОКРУГ:\n").append(worldContext).append("\n\n");
        if (chatTranscript != null && !chatTranscript.isBlank()) {
            sb.append("ПОСЛЕДНИЕ СООБЩЕНИЯ В ЧАТЕ СЕРВЕРА:\n").append(chatTranscript).append("\n\n");
        }
        sb.append("ЗАДАЧА:\n").append(triggerInstruction);
        return sb.toString();
    }

    private static AiReply parseReplyAndTags(String raw) {
        String text = raw.trim();
        String gesture = null;
        String actionTag = null;

        Matcher actionMatcher = ACTION_TAG_PATTERN.matcher(text);
        if (actionMatcher.find()) {
            actionTag = actionMatcher.group(1).toUpperCase(Locale.ROOT);
            text = actionMatcher.replaceAll("").trim();
        }

        String[] tags = {"[NOD]", "[SHAKE]", "[BOW]", "[THINK]", "[DRAMA]", "[APPLAUD]", "[THREATEN]", "[DANCE]"};
        for (String tag : tags) {
            if (text.toUpperCase(Locale.ROOT).startsWith(tag)) {
                gesture = tag.substring(1, tag.length() - 1);
                text = text.substring(tag.length()).trim();
                break;
            }
        }

        if ((text.startsWith("«") && text.endsWith("»")) || (text.startsWith("\"") && text.endsWith("\""))) {
            text = text.substring(1, text.length() - 1).trim();
        }
        return new AiReply(text, gesture, actionTag);
    }
}
