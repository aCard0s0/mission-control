package missioncontrol.mcp;

import java.util.List;

/** Redacted catalog record returned to the UI and Agent integration layer. */
public record McpServerDto(
    String id,
    String name,
    String description,
    /** Where this entry comes from, for a human to open. Documentation only. */
    String repoUrl,
    String kind,
    String hostId,
    String serviceKey,
    String transport,
    String url,
    String connectionUrl,
    String image,
    String platform,
    List<String> entrypoint,
    List<String> command,
    String stdioCommand,
    List<String> args,
    Integer internalPort,
    Integer publishedPort,
    String path,
    String crossHostUrl,
    List<ConfigValueDto> environment,
    List<ConfigValueDto> headers,
    List<VolumeSpec> volumes,
    HealthcheckSpec healthcheck,
    List<SupportServiceDto> supportServices,
    String desiredState,
    String runtimeState,
    String operationState,
    String operationError,
    long revision,
    long appliedRevision,
    boolean pendingChanges,
    String checkStatus,
    String checkError,
    Long checkedAt,
    Long latencyMs,
    long createdAt,
    long updatedAt,
    /** How many agent profiles carry this entry — the copies a delete disables first. */
    int linkedAgents,
    /** When a managed service last started, which — because every start and apply pulls — is the
     *  last moment its image was checked against the registry. Null unless it is running. */
    Long imageAsOf,
    /** Whether the registry publishes a different image on this tag than the container runs.
     *  Null when that cannot be told: no container, no repo digest, not a Docker Hub image,
     *  registry lookups disabled or unreachable. */
    Boolean imageUpdate) {}
