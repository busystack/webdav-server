package org.busystack.webdav;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.UUID;
import org.busystack.dav.protocol.DavException;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MissingServletRequestParameterException;

@RestController
@RequestMapping("/api/v1")
class RetentionController {
  private final FileTree tree;
  private final FileAccess access;
  RetentionController(FileTree tree,FileAccess access){this.tree=tree;this.access=access;}

  @GetMapping("/shares")
  java.util.List<FileAccess.Share> shares(Authentication auth){
    return access.shares(UUID.fromString(auth.getName()));
  }

  private int offset(int value){
    if(value<0||value>Integer.MAX_VALUE-100)throw new DavException(400,null);
    return value;
  }

  @GetMapping("/history")
  FileTree.Page<FileTree.Revision> history(Authentication auth,HttpServletRequest request,
      @RequestParam String href,@RequestParam(defaultValue="0") int offset){
    return tree.history(UUID.fromString(auth.getName()),tree.path(href),request,offset(offset));
  }

  @PostMapping("/history/{version}/restore")
  ResponseEntity<Void> restore(Authentication auth,HttpServletRequest request,
      @PathVariable UUID version,@RequestParam String href){
    var restored=tree.restore(UUID.fromString(auth.getName()),tree.path(href),version,request);
    return ResponseEntity.noContent().eTag(restored.tag()).build();
  }

  @GetMapping("/trash")
  FileTree.Page<FileTree.Removed> trash(Authentication auth,@RequestParam(defaultValue="0") int offset){
    return tree.trash(UUID.fromString(auth.getName()),offset(offset));
  }

  @PostMapping("/trash/{id}/restore")
  ResponseEntity<Void> recover(Authentication auth,HttpServletRequest request,@PathVariable UUID id){
    String href=tree.recover(UUID.fromString(auth.getName()),id,request);
    return ResponseEntity.created(URI.create(href)).build();
  }

  @DeleteMapping("/trash/{id}")
  ResponseEntity<Void> purge(Authentication auth,@PathVariable UUID id){
    tree.purge(UUID.fromString(auth.getName()),id);
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(DavException.class)
  ProblemDetail rejected(DavException error){
    return ProblemDetail.forStatus(HttpStatusCode.valueOf(error.status()));
  }

  @ExceptionHandler({MissingServletRequestParameterException.class,MethodArgumentTypeMismatchException.class})
  ProblemDetail malformed(){
    return ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
  }
}
