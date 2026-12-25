package missioncontrol.fleet;

import jakarta.validation.Valid;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import missioncontrol.agents.RoutedFiles;
import missioncontrol.agents.api.FileContentDto;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.FileWrittenDto;
import missioncontrol.agents.api.MoveFileRequest;
import missioncontrol.agents.api.WriteFileRequest;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.Audited;
import missioncontrol.errors.RefusedException;
import missioncontrol.framework.AgentFiles;
import missioncontrol.hosts.HostService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The files the agents of one container share. What may be touched is {@link AgentFiles}' rule. */
@RestController
@RequestMapping("/api/containers/{hostId}/{id}/files")
class ContainerFilesController {

  private final RoutedFiles files;
  private final HostService hosts;

  ContainerFilesController(RoutedFiles files, HostService hosts) {
    this.files = files;
    this.hosts = hosts;
  }

  @GetMapping
  FileListingDto list(@PathVariable String hostId, @PathVariable String id,
      @RequestParam(defaultValue = "") String path) {
    return files.list(hosts.requireConnected(hostId), id, path);
  }

  @GetMapping("/content")
  FileContentDto read(@PathVariable String hostId, @PathVariable String id, @RequestParam String path,
      @RequestParam(defaultValue = "0") long offset,
      @RequestParam(defaultValue = "65536") int limit) {
    if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
    if (limit < 1 || limit > AgentFiles.MAX_READ_BYTES) {
      throw new IllegalArgumentException("limit must be between 1 and " + AgentFiles.MAX_READ_BYTES);
    }
    return files.read(hosts.requireConnected(hostId), id, path, offset, limit);
  }

  @Audited(needsMcpExec = true)
  @PutMapping("/content")
  FileWrittenDto write(@PathVariable String hostId, @PathVariable String id,
      @Valid @RequestBody WriteFileRequest request) {
    AuditLog.detail(request.path());
    byte[] content = "base64".equals(request.encoding())
        // line breaks are how many encoders write it; anything else in it is a damaged file
        ? Base64.getDecoder().decode(request.content().replaceAll("\\s", ""))
        : request.content().getBytes(StandardCharsets.UTF_8);
    if (content.length > AgentFiles.MAX_WRITE_BYTES) {
      throw new RefusedException(HttpStatus.PAYLOAD_TOO_LARGE,
          "a file written here may be " + AgentFiles.MAX_WRITE_BYTES + " bytes at most");
    }
    return files.write(hosts.requireConnected(hostId), id, request.path(), content, request.mode(),
        request.ifSha256());
  }

  @Audited(needsMcpExec = true)
  @PostMapping("/move")
  FileWrittenDto move(@PathVariable String hostId, @PathVariable String id,
      @Valid @RequestBody MoveFileRequest request) {
    AuditLog.detail(request.from() + " → " + request.to());
    return files.move(hosts.requireConnected(hostId), id, request.from(), request.to(),
        request.overwrite());
  }

  @Audited(needsMcpExec = true)
  @DeleteMapping
  ResponseEntity<Void> delete(@PathVariable String hostId, @PathVariable String id,
      @RequestParam String path, @RequestParam(defaultValue = "false") boolean recursive) {
    AuditLog.detail(path);
    files.delete(hosts.requireConnected(hostId), id, path, recursive);
    return ResponseEntity.noContent().build();
  }
}
