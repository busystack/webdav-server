package org.busystack.webdav;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.busystack.dav.protocol.DavException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Scan the entire pinned object before any full or partial representation leaves the server. */
@Component
final class DownloadScanner {
  private final UnixDomainSocketAddress address;
  private final long maximum;
  private final int timeout;
  private final Semaphore slots=new Semaphore(4);

  DownloadScanner(@Value("${busystack.clamd.required:false}") boolean required,
      @Value("${busystack.clamd.socket:}") String socket,
      @Value("${busystack.clamd.maximum:26214400}") long maximum,
      @Value("${busystack.clamd.seconds:120}") int timeout){
    if(required&&socket.isBlank()||!socket.isBlank()&&!Path.of(socket).isAbsolute()
        ||maximum<1||timeout<1||timeout>3600)
      throw new IllegalArgumentException("Invalid ClamAV scan configuration");
    this.address=socket.isBlank()?null:UnixDomainSocketAddress.of(socket);
    this.maximum=maximum;
    this.timeout=timeout;
  }

  void verify(BlobStore storage,UUID id,long length){
    if(address==null)return;
    if(length>maximum)throw new DavException(403,null);
    if(!slots.tryAcquire())throw new DavException(503,null);
    try(var socket=SocketChannel.open(StandardProtocolFamily.UNIX)){
      // Bound connect, write and read as one exchange. Clamd local sockets
      // carry no authentication, so never accept an address from a client.
      var watchdog=Thread.ofVirtual().start(()->{
        try{
          TimeUnit.SECONDS.sleep(timeout);
          socket.close();
        }catch(InterruptedException done){
          Thread.currentThread().interrupt();
        }catch(IOException ignored){}
      });
      try{
        socket.connect(address);
        var command=new DataOutputStream(Channels.newOutputStream(socket));
        command.writeBytes("zINSTREAM\0");
        try(var input=storage.open(id)){
          var data=new byte[65536];
          long remaining=length;
          for(int count;(count=input.read(data))!=-1;){
            if((remaining-=count)<0)throw new IOException("Object longer than expected");
            if(count>0){
              command.writeInt(count);
              command.write(data,0,count);
            }
          }
          if(remaining!=0)throw new IOException("Object shorter than expected");
        }
        command.writeInt(0);
        var response=Channels.newInputStream(socket);
        var reply=new ByteArrayOutputStream();
        while(reply.size()<1024){
          int ch=response.read();
          if(ch<0)break;
          if(ch==0){
            String verdict=reply.toString(StandardCharsets.US_ASCII);
            if(verdict.equals("stream: OK"))return;
            if(verdict.startsWith("stream: ")&&verdict.endsWith(" FOUND"))throw new DavException(403,null);
            break;
          }
          reply.write(ch);
        }
        throw new IOException("No clean scanner verdict");
      }finally{
        watchdog.interrupt();
      }
    }catch(IOException unavailable){
      throw new DavException(503,null);
    }finally{
      slots.release();
    }
  }
}
