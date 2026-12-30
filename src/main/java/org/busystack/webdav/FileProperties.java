package org.busystack.webdav;

import static org.busystack.dav.protocol.DavXml.d;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.xml.namespace.QName;
import org.busystack.dav.protocol.DavAcl;

/** PROPFIND and SEARCH must agree on property existence, including empty values. */
final class FileProperties {
  private FileProperties() {}

  // RFC 3253 §3.1.3 describes method support, independent of current ACL grants.
  static List<String> methods(boolean folder,boolean root,boolean mounted) {
    var names=new java.util.ArrayList<>(List.of("OPTIONS","PROPFIND","PROPPATCH","REPORT","SEARCH",
        "LOCK","UNLOCK"));
    if (!folder) names.addAll(List.of("GET","HEAD","PUT"));
    if (folder && !mounted) names.add("ACL");
    if (!root) names.addAll(List.of("COPY","MOVE","DELETE"));
    return names;
  }

  static Set<QName> live(boolean folder) {
    var keys = new LinkedHashSet<>(List.of(d("resourcetype"), d("displayname"), d("creationdate"),
        d("supportedlock"), d("lockdiscovery"), d("quota-used-bytes"), d("quota-available-bytes"),
        d("supported-method-set"), d("supported-query-grammar-set"), d("owner"), d("current-user-principal"),
        d("principal-collection-set"), d("supported-report-set")));
    keys.addAll(DavAcl.PROPERTIES);
    if (folder) keys.add(d("sync-token"));
    else keys.addAll(List.of(d("getcontentlength"), d("getcontenttype"), d("getlastmodified"), d("getetag")));
    return keys;
  }
}
