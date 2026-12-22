package io.hermes.missioncontrol.agents.api;

import java.util.List;

/**
 * One page of a profile's recorded conversations, with what the page leaves out.
 *
 * <p>The listing used to be a bare array capped at 200 with no way to tell a profile that had
 * exactly 200 sessions from one that had two thousand — which is the difference between a
 * backup that is complete and one that is not. In the body rather than a header because the
 * MCP gateway hands an agent the status and the body and nothing else.
 *
 * @param total    unarchived sessions in the store — what paging through this route reaches
 * @param archived sessions this listing never returns; the export route includes them
 */
public record SessionPageDto(
    List<SessionDto> sessions,
    int total,
    int archived,
    int limit,
    int offset) {
}
