package missioncontrol.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A route that runs code in a container, or changes what will: every call is kept in {@link AuditLog}. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Audited {

  /** Whether an MCP caller also needs {@code MC_MCP_EXEC} — see {@link McpExecSwitch}. */
  boolean needsMcpExec() default false;
}
