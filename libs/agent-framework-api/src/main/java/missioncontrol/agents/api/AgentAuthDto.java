package missioncontrol.agents.api;

/**
 * Whether an agent can reach its model with a login of its own, where the framework has one.
 *
 * <p>These three fields and no more. What the framework reports also names the account — its
 * email, its organisation — and neither is anybody's business who only asks whether a run would
 * work.
 *
 * @param method how it is signed in, in the framework's own word ({@code claude.ai},
 *               {@code api_key}, …); null when it is not
 * @param plan   the subscription behind the login; null for an API key, and when unknown
 */
public record AgentAuthDto(boolean signedIn, String method, String plan) {
}
