package missioncontrol.credentials.api;

/**
 * One entry of a credential as the API exposes it.
 *
 * <p>{@code value} carries the stored text only when the entry is not secret — a messaging
 * platform's home channel, a base URL. A secret entry reports {@code set} and
 * {@code recoverable} and returns no value, not even a suffix: the dropdown that consumes this
 * posts an id back and never handles key material itself. Over MCP a value that looks like a
 * secret is replaced whatever its flag says.
 */
public record CredentialEntryDto(
    String key,
    String value,
    boolean secret,
    boolean set,
    boolean recoverable,
    /** What a provider said against this entry the last time Mission Control used it, or null.
     *  Null is "nothing known", not "verified": only the keys the model-catalog refresh borrows
     *  (Anthropic, OpenAI) are ever sent anywhere, and the finding is forgotten on restart.
     *  Also set on an entry that is not marked secret and looks like one. */
    String problem) {
}
