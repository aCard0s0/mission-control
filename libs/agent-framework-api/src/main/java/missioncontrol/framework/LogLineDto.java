package missioncontrol.framework;

public record LogLineDto(long ts, String level, String source, String msg) {}
