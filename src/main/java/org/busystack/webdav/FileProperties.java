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

  static Set<QName> live(boolean folder) {
    var keys = new LinkedHashSet<>(List.of(d("resourcetype"), d("displayname"),
        d("supportedlock"), d("lockdiscovery"), d("quota-used-bytes"), d("quota-available-bytes"),
        d("supported-query-grammar-set"), d("owner"), d("current-user-principal"),
        d("principal-collection-set"), d("supported-report-set")));
    keys.addAll(DavAcl.PROPERTIES);
    if (folder) keys.add(d("sync-token"));
    else keys.addAll(List.of(d("getcontentlength"), d("getcontenttype"), d("getlastmodified"), d("getetag")));
    return keys;
  }
}
