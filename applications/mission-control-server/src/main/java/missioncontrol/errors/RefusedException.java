package missioncontrol.errors;

import org.springframework.http.HttpStatus;

/** A request turned down for a reason with a status of its own, such as 403 or 413. */
public class RefusedException extends RuntimeException {

  private final HttpStatus status;

  public RefusedException(HttpStatus status, String message) {
    super(message);
    this.status = status;
  }

  public HttpStatus status() {
    return status;
  }
}
