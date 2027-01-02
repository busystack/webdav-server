package org.busystack.webdav;

import static org.assertj.core.api.Assertions.*;

import java.io.*;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.busystack.dav.protocol.DavException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DownloadScannerTest {
  @TempDir Path directory;

  @Test void rangeRequiresCleanVerdictOverEntireObject()throws Exception{
    byte[] data=new byte[65539];
    new java.util.Random(7).nextBytes(data);
    var path=directory.resolve("av");
    UUID key=UUID.randomUUID();
    var local=new LocalBlobs(directory);
    local.write(key,new ByteArrayInputStream(data),data.length);
    var now=Instant.now();
    var node=new FileTree.Node(UUID.randomUUID(),UUID.randomUUID(),"file",false,1,UUID.randomUUID(),
        key,data.length,"application/octet-stream",now,now,null);
    var scanner=new DownloadScanner(true,path.toString(),data.length,5);
    var controller=new FilesController(null,local,null,scanner,new UploadPolicy("opaque"));
    var request=new MockHttpServletRequest("GET","/dav/file");
    request.addHeader("Range","bytes=1-2");
    try(var peer=ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        var executor=Executors.newVirtualThreadPerTaskExecutor()){
      peer.bind(UnixDomainSocketAddress.of(path));
      for(String verdict:new String[]{"stream: OK\0","stream: Fixture FOUND\0","stream: error ERROR\0","stream: OK"}){
        var received=executor.submit(()->{
          try(var connection=peer.accept()){
            var input=new DataInputStream(Channels.newInputStream(connection));
            assertThat(input.readNBytes(10)).isEqualTo("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
            var seen=new ByteArrayOutputStream();
            for(int count;(count=input.readInt())!=0;){
              assertThat(count).isBetween(1,65536);
              seen.write(input.readNBytes(count));
            }
            Channels.newOutputStream(connection).write(verdict.getBytes(StandardCharsets.US_ASCII));
            return seen.toByteArray();
          }
        });
        var response=new MockHttpServletResponse();
        if(verdict.equals("stream: OK\0")){
          controller.stream(request,response,node);
          assertThat(response.getStatus()).isEqualTo(206);
          assertThat(response.getContentAsByteArray()).containsExactly(data[1],data[2]);
        }else{
          assertThatThrownBy(()->controller.stream(request,response,node)).isInstanceOfSatisfying(
              DavException.class,failure->assertThat(failure.status()).isEqualTo(verdict.contains("FOUND")?403:503));
          assertThat(response.getContentAsByteArray()).isEmpty();
          assertThat(response.getHeader("Content-Range")).isNull();
        }
        assertThat(received.get()).isEqualTo(data);
      }
    }
    assertThatThrownBy(()->scanner.verify(local,key,data.length))
        .isInstanceOfSatisfying(DavException.class,failure->assertThat(failure.status()).isEqualTo(503));
    assertThatThrownBy(()->scanner.verify(local,key,data.length+1))
        .isInstanceOfSatisfying(DavException.class,failure->assertThat(failure.status()).isEqualTo(403));
    assertThatThrownBy(()->new DownloadScanner(true,"",25,1)).isInstanceOf(IllegalArgumentException.class);
  }
}
