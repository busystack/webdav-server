package org.busystack.webdav;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** RFC 9110 §§13–14. Assert the exact read sent to storage, including offsets beyond 2 GiB. */
class FileRangeTest {
  private static final long SIZE=2_147_483_703L;
  private static final Instant MODIFIED=Instant.parse("2026-07-01T15:30:59.812Z");
  private final FileTree.Node file=new FileTree.Node(UUID.randomUUID(),UUID.randomUUID(),"file",
      false,1,UUID.randomUUID(),UUID.randomUUID(),SIZE,"application/octet-stream",MODIFIED,MODIFIED,null);
  private record Read(UUID blob,long start,long count) {}
  private final List<Read> reads=new ArrayList<>();
  private final FilesController controller=new FilesController(null,new BlobStore(){
    public Stored write(UUID key,InputStream in,long expected){throw new AssertionError();}
    public InputStream open(UUID key){throw new AssertionError();}
    public void remove(UUID key){throw new AssertionError();}
    public void read(UUID key,long start,long count,OutputStream out){reads.add(new Read(key,start,count));}
  },null,new DownloadScanner(false,"",1,1),new UploadPolicy("opaque"));

  private MockHttpServletResponse request(String method,String range,String... headers)throws IOException{
    var request=new MockHttpServletRequest(method,"/dav/file");
    request.addHeader("Range",range);
    for(int i=0;i<headers.length;i+=2)request.addHeader(headers[i],headers[i+1]);
    var response=new MockHttpServletResponse();
    reads.clear();
    controller.stream(request,response,file);
    return response;
  }

  @Test void resumeReadsOnlySelectedBytesEvenPastIntegerAndLongLimits()throws IOException{
    for(String range:List.of("bytes=2147483648-","bytes=-55","bytes=2147483648-92233720368547758080")){
      var response=request("GET",range,"If-Range",file.etag());
      assertThat(response.getStatus()).isEqualTo(206);
      assertThat(response.getHeader("Content-Range")).isEqualTo("bytes 2147483648-2147483702/2147483703");
      assertThat(response.getContentLengthLong()).isEqualTo(55);
      assertThat(reads).containsExactly(new Read(file.blob(),2147483648L,55));
    }
    var suffix=request("GET","bytes=-92233720368547758080");
    assertThat(suffix.getHeader("Content-Range")).isEqualTo("bytes 0-2147483702/2147483703");
    assertThat(reads).containsExactly(new Read(file.blob(),0,SIZE));
  }

  @Test void optionalWhitespaceFollowsEqualsAndNeverSplitsPositions()throws IOException{
    for(String ows:List.of(" ","\t"," \t  ")){
      var response=request("GET","bytes="+ows+"1-4");
      assertThat(response.getStatus()).isEqualTo(206);
      assertThat(response.getHeader("Content-Range")).isEqualTo("bytes 1-4/2147483703");
      assertThat(reads).containsExactly(new Read(file.blob(),1,4));
    }
    for(String invalid:List.of("bytes= 1 -4","bytes= 1- 4","bytes= 1-0","bytes= -0")){
      assertThat(request("GET",invalid).getStatus()).isEqualTo(416);
      assertThat(reads).isEmpty();
    }
  }

  @Test void dateWeakAndRepeatedValidatorsCannotAuthorizeAPartialRead()throws IOException{
    for(String[] headers:List.of(new String[]{"If-Range","Wed, 01 Jul 2026 15:30:59 GMT"},
        new String[]{"If-Range","W/"+file.etag()},new String[]{"If-Range",file.etag(),"If-Range",file.etag()},
        new String[]{"Range","bytes=5-8"})){
      var response=request("GET","bytes=1-4",headers);
      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getHeader("Content-Range")).isNull();
      assertThat(reads).containsExactly(new Read(file.blob(),0,SIZE));
    }
  }

  @Test void preconditionsAndHeadPreventAnyBodyRead()throws IOException{
    String impossible="bytes=92233720368547758080-";
    var invalid=request("GET",impossible);
    assertThat(invalid.getStatus()).isEqualTo(416);
    assertThat(invalid.getHeader("Content-Range")).isEqualTo("bytes */2147483703");
    assertThat(reads).isEmpty();
    assertThat(request("GET",impossible,"If-None-Match",file.etag()).getStatus()).isEqualTo(304);
    assertThat(reads).isEmpty();
    var head=request("HEAD",impossible);
    assertThat(head.getStatus()).isEqualTo(200);
    assertThat(head.getContentLengthLong()).isEqualTo(SIZE);
    assertThat(reads).isEmpty();
  }
}
