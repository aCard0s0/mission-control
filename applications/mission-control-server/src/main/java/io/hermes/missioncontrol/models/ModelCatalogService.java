package io.hermes.missioncontrol.models;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hermes.missioncontrol.agents.ModelProviderRegistry;
import io.hermes.missioncontrol.credentials.CredentialService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ModelCatalogService {

  private static final Logger log = LoggerFactory.getLogger(ModelCatalogService.class);

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final List<String> OPENAI_EXCLUDED = List.of(
      "embedding", "audio", "realtime", "image", "tts", "whisper", "moderation", "transcribe");

  /**
   * The providers whose model list can be read with no credential at all, measured
   * against each endpoint rather than taken from documentation:
   *
   * <pre>
   *   openrouter  openrouter.ai/api/v1/models                200
   *   nvidia      integrate.api.nvidia.com/v1/models         200
   *   nous        inference-api.nousresearch.com/v1/models    200
   * </pre>
   *
   * <p>Everything else in {@link io.hermes.missioncontrol.agents.ModelProviderRegistry}
   * answers 401 (Anthropic, OpenAI, xAI, DeepSeek, Kimi, Z.AI, StepFun, MiniMax) or 403
   * (Google AI Studio) without a key. The background job reads those only when a saved
   * credential holds their key ({@link #KEYED_CATALOGS}); otherwise they keep their curated
   * list until {@link #live} reads them with a key the caller supplies.
   */
  static final List<String> PUBLIC_CATALOGS = List.of("openrouter", "nvidia", "nous");

  /** Providers with a fetcher that needs a key. The refresh borrows one from a saved
   *  credential when there is one; a fetched list is stored either way, so one read with a
   *  key — by the job or by an operator in the picker — is what every later picker gets. */
  static final List<String> KEYED_CATALOGS = List.of("anthropic", "openai-api");

  private final ModelCatalogProperties props;
  private final ModelCatalogRepository repository;
  private final CredentialService credentials;
  private final ObjectMapper objectMapper;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

  /** The failure last logged per provider — see {@link #isNews}. */
  private final java.util.Map<String, String> lastFailure =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final java.time.format.DateTimeFormatter CHECKED_AT =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
          .withZone(java.time.ZoneOffset.UTC);

  public ModelCatalogService(
      ModelCatalogProperties props, ModelCatalogRepository repository,
      CredentialService credentials, ObjectMapper objectMapper) {
    this.props = props;
    this.repository = repository;
    this.credentials = credentials;
    this.objectMapper = objectMapper;
  }

  /**
   * What the picker should offer for this provider.
   *
   * <p>A refreshed list wins over the curated one: it came from the provider itself and
   * says so through {@code source}, which is how the page can tell an operator whether it
   * is looking at today's models or at what this app shipped with.
   */
  public ModelCatalogDto configured(String provider) {
    String normalized = normalize(provider);
    List<String> refreshed = repository.models(normalized);
    if (!refreshed.isEmpty()) {
      return new ModelCatalogDto(normalized, refreshed, "catalog");
    }
    return new ModelCatalogDto(normalized, configuredModels(normalized), "config");
  }

  /**
   * Re-reads every keyless provider, plus every keyed one a saved credential can unlock, and
   * stores what came back. Never throws: one provider being down must not stop the others
   * being refreshed, and the whole job runs unattended twice a day with nobody to catch
   * anything it raised.
   *
   * @return the providers that were actually updated
   */
  public List<String> refreshAll() {
    List<String> refreshed = new ArrayList<>();
    for (String provider : PUBLIC_CATALOGS) {
      if (refresh(provider, null)) refreshed.add(provider);
    }
    for (String provider : KEYED_CATALOGS) {
      savedKeyFor(provider).ifPresent(saved -> {
        if (refresh(provider, saved.value(), saved.credentialId())) refreshed.add(provider);
      });
    }
    return refreshed;
  }

  /** A saved credential's key for this provider's variable, or empty when none holds one —
   *  or when the one that does cannot be opened, which is the operator's problem to fix on
   *  the Credentials page, not this job's to report twice a day. */
  private Optional<CredentialService.SavedKey> savedKeyFor(String provider) {
    String envVar = ModelProviderRegistry.envVar(provider);
    if (envVar == null) return Optional.empty();
    try {
      return credentials.anySavedKeyFor(envVar);
    } catch (RuntimeException e) {
      if (isNews(provider, "saved " + envVar + " unusable: " + e)) {
        log.warn("model catalog refresh for {} skipped — saved {} unusable: {}", provider, envVar,
            e.toString());
      }
      return Optional.empty();
    }
  }

  /**
   * Whether this failure differs from the last one reported for the provider. The job runs
   * twice a day for as long as the process lives; a key that was revoked in March would
   * otherwise write the same line every twelve hours until someone noticed the log.
   */
  private boolean isNews(String provider, String failure) {
    return !failure.equals(lastFailure.put(provider, failure));
  }

  /**
   * Lays a provider's verdict at the saved credential it was asked with, or lifts it.
   *
   * <p>Only a 401 or a 403 blames the key. A timeout or a 5xx is the provider's bad day, and
   * marking a good key as broken because of it would send an operator to replace it.
   */
  private void noteCredential(String provider, String credentialId, Exception failure) {
    String envVar = ModelProviderRegistry.envVar(provider);
    if (credentialId == null || envVar == null) return;
    if (failure == null) {
      credentials.reportProblem(credentialId, envVar, null);
    } else if (failure instanceof ProviderHttpException http
        && (http.status == 401 || http.status == 403)) {
      credentials.reportProblem(credentialId, envVar, "rejected by " + provider + " (HTTP "
          + http.status + "), checked " + CHECKED_AT.format(java.time.Instant.now()));
    }
  }

  /** A provider answering outside 2xx, with the status kept so a 401 can be told from a 503. */
  static final class ProviderHttpException extends IllegalStateException {
    final int status;

    ProviderHttpException(int status) {
      super("provider returned HTTP " + status);
      this.status = status;
    }
  }

  /** One keyless provider. False when it could not be read, or answered with nothing usable. */
  public boolean refresh(String provider) {
    return refresh(provider, null);
  }

  private boolean refresh(String provider, String apiKey) {
    return refresh(provider, apiKey, null);
  }

  /** {@code credentialId} is the saved credential {@code apiKey} came from, or null. */
  private boolean refresh(String provider, String apiKey, String credentialId) {
    String normalized = normalize(provider);
    try {
      List<String> models = fetch(normalized, apiKey);
      noteCredential(normalized, credentialId, null);   // it authenticated, whatever came back
      if (!store(normalized, models)) {
        // 200-with-nothing is far more likely a changed response shape than a vendor
        // with no models, and storing it would empty the picker on the strength of a guess
        if (isNews(normalized, "returned no models")) {
          log.warn("model catalog refresh for {} returned no models — keeping the previous list",
              normalized);
        }
        return false;
      }
      boolean recovered = lastFailure.remove(normalized) != null;
      log.info("model catalog refreshed for {}: {} models{}", normalized, models.size(),
          recovered ? " (recovered)" : "");
      return true;
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      noteCredential(normalized, credentialId, e);
      // the stored list stays exactly as it was; a provider that is down for a day
      // costs the picker nothing
      if (isNews(normalized, e.getMessage() == null ? e.toString() : e.getMessage())) {
        log.warn("model catalog refresh for {} failed: {}{}", normalized, e.getMessage(),
            credentialId == null ? "" : " — using saved credential " + credentialId);
      }
      return false;
    }
  }

  /** Replaces the stored list, unless the provider answered with nothing. */
  private boolean store(String provider, List<String> models) {
    if (models.isEmpty()) return false;
    repository.replace(provider, models, System.currentTimeMillis());
    return true;
  }

  /**
   * Live list from the provider API; falls back to the configured list.
   *
   * <p>What came back is stored too. A key-only provider's list used to be current for exactly
   * the operator who typed a key into one dialog, and shipped-with for everyone else — so the
   * one read a key makes possible now serves every later picker, the same way the job's does.
   */
  public ModelCatalogDto live(String provider, String apiKey) {
    return live(provider, apiKey, null);
  }

  /** As {@link #live(String, String)}, for a key that came from the saved credential named. */
  public ModelCatalogDto live(String provider, String apiKey, String credentialId) {
    String normalized = normalize(provider);
    // resolve the fallback defensively: a provider the registry lists but has no
    // curated CSV for (gemini, xai, …) must yield an empty live list, not a 404
    List<String> configured = configuredModelsOrEmpty(normalized);
    try {
      List<String> models = fetch(normalized, apiKey);
      noteCredential(normalized, credentialId, null);
      store(normalized, models);
      return new ModelCatalogDto(normalized, models, "live");
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      noteCredential(normalized, credentialId, e);
      log.warn("live model fetch for {} failed: {}", normalized, e.toString());
      return new ModelCatalogDto(normalized, configured, "config");
    }
  }

  private List<String> configuredModels(String provider) {
    String csv = switch (provider) {
      case "anthropic" -> props.anthropic();
      case "openai-api" -> props.openai();
      case "nous" -> props.nous();
      case "openrouter" -> props.openrouter();
      case "nvidia" -> props.nvidia();
      default -> throw new NoSuchElementException("unknown model provider: " + provider);
    };
    List<String> models = new ArrayList<>();
    for (String entry : (csv == null ? "" : csv).split(",")) {
      String trimmed = entry.trim();
      if (!trimmed.isEmpty()) models.add(trimmed);
    }
    return models;
  }

  /** {@link #configuredModels} but empty (not an exception) for providers with no
   *  curated list — the live path offers those a free-text id rather than a 404. */
  private List<String> configuredModelsOrEmpty(String provider) {
    try {
      return configuredModels(provider);
    } catch (NoSuchElementException e) {
      return List.of();
    }
  }

  /** The provider's own list, or empty for one this app has no fetcher for. */
  private List<String> fetch(String provider, String apiKey) throws Exception {
    return switch (provider) {
      case "anthropic" -> fetchAnthropic(apiKey);
      case "openai-api" -> fetchOpenai(apiKey);
      case "openrouter" -> fetchOpenrouter(apiKey);
      case "nvidia" -> fetchKeyless("https://integrate.api.nvidia.com/v1/models");
      // Nous is an OAuth account for *inference*, which is why nothing here holds a key for
      // it — but its model list is served without one, so the default provider no longer has
      // to sit on a hand-written list.
      case "nous" -> fetchKeyless("https://inference-api.nousresearch.com/v1/models");
      default -> List.of();
    };
  }

  /** A provider whose listing endpoint takes no credential; both are OpenAI-shaped. */
  private List<String> fetchKeyless(String url) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
    return modelIds(send(request), id -> true);
  }

  private List<String> fetchAnthropic(String apiKey) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/models"))
        .timeout(TIMEOUT)
        .header("x-api-key", apiKey)
        .header("anthropic-version", "2023-06-01")
        .GET()
        .build();
    return modelIds(send(request), id -> true);
  }

  private List<String> fetchOpenai(String apiKey) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/models"))
        .timeout(TIMEOUT)
        .header("Authorization", "Bearer " + apiKey)
        .GET()
        .build();
    return modelIds(send(request), ModelCatalogService::isOpenaiChatModel);
  }

  /** OpenRouter's model list is public; the key is optional and only sent when present. */
  private List<String> fetchOpenrouter(String apiKey) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("https://openrouter.ai/api/v1/models"))
        .timeout(TIMEOUT)
        .GET();
    if (apiKey != null && !apiKey.isBlank()) {
      builder.header("Authorization", "Bearer " + apiKey);
    }
    return modelIds(send(builder.build()), id -> true);
  }

  /**
   * Sends a provider request and returns its body. Package-private and non-static so a test can
   * substitute it: the three fetch methods above address the real provider APIs by hostname, so
   * the request they build — and the filtering of what comes back — is otherwise unreachable
   * without calling Anthropic, OpenAI or OpenRouter for real.
   */
  String send(HttpRequest request) throws Exception {
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() / 100 != 2) {
      throw new ProviderHttpException(response.statusCode());
    }
    return response.body();
  }

  /** Preserves the provider API's own order, matching the configured (curated)
   *  path which keeps its authored order — so both catalog sources order models
   *  the same way (by source) rather than one alpha-sorting and the other not. */
  private List<String> modelIds(String body, Predicate<String> filter) throws Exception {
    JsonNode root = objectMapper.readTree(body);
    List<String> models = new ArrayList<>();
    for (JsonNode entry : root.path("data")) {
      String id = entry.path("id").asText("");
      if (!id.isBlank() && filter.test(id)) models.add(id);
    }
    return models;
  }

  /** Chat-capable families only: gpt-* and o1/o3/... reasoning models. */
  private static boolean isOpenaiChatModel(String id) {
    String lower = id.toLowerCase(Locale.ROOT);
    if (!lower.startsWith("gpt-") && !lower.matches("o\\d.*")) return false;
    return OPENAI_EXCLUDED.stream().noneMatch(lower::contains);
  }

  /** The registry's spelling, so a catalog asked for under a key hermes has since renamed
   *  (`openai`, now `openai-api`) still answers, and answers under the current key. */
  private String normalize(String provider) {
    return ModelProviderRegistry.normalizeKey(provider);
  }
}
