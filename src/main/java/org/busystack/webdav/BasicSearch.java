package org.busystack.webdav;

import static org.busystack.dav.protocol.DavXml.*;

import java.net.URI;
import java.util.*;
import java.time.OffsetDateTime;
import org.busystack.dav.protocol.DavException;
import org.w3c.dom.Element;

/** Fixed SQL vocabulary for RFC 5323. All client literal values are bound parameters. */
final class BasicSearch {
  private static final Map<String,String> FIELDS=Map.of(
      "displayname","(CASE WHEN n.parent_id IS NULL THEN COALESCE(n.label,'Files') ELSE COALESCE(n.label,n.name) END) COLLATE \"C\"",
      "getcontentlength","b.bytes",
      "creationdate","n.born_at",
      "getcontenttype","v.media_type COLLATE \"C\"",
      "getlastmodified","date_trunc('second',GREATEST(v.created_at,n.mapped_at))",
      "getetag","(chr(34) || v.id::text || chr(34)) COLLATE \"C\"");
  private static final Map<String,String> OPS=Map.of("eq","=","lt","<","gt",">","lte","<=","gte",">=","like","LIKE");
  private static final List<String> ORDER=List.of("select","from","where","orderby","limit");
  final boolean schema;
  final Element selection;
  final List<String> scope;
  final int depth;
  final String predicate,ordering;
  final int limit;
  final List<Object> values=new ArrayList<>();
  private int expressions;

  private static DavException invalid(){return new DavException(422,null);}
  private static void structural(Element node){
    if(!scalarText(node).isBlank())throw invalid();
  }

  private static Element single(Element node){
    structural(node);
    var children=children(node);
    if(children.size()!=1)throw invalid();
    return children.getFirst();
  }

  private static String field(Element element){
    if(!is(element,DAV,"prop"))throw invalid();
    var item=single(element);
    if(!children(item).isEmpty()||!scalarText(item).isBlank())throw invalid();
    var key=name(item);
    if(!DAV.equals(key.getNamespaceURI())||!FIELDS.containsKey(key.getLocalPart()))throw invalid();
    return key.getLocalPart();
  }

  BasicSearch(FileTree files,String arbiter,Element request){
    schema=is(request,DAV,"query-schema-discovery");
    if(!schema&&!is(request,DAV,"searchrequest"))throw new DavException(400,null);
    var query=single(request);
    if(!is(query,DAV,"basicsearch"))throw new DavException(403,d("search-grammar-supported"));
    structural(query);
    int last=-1;
    for(var part:children(query)){
      structural(part);
      int current=ORDER.indexOf(part.getLocalName());
      if(!DAV.equals(part.getNamespaceURI())||current<=last||schema&&current!=1)throw invalid();
      last=current;
    }
    var from=required(query,DAV,"from");
    if(children(from).size()>1)throw new DavException(403,d("search-multiple-scope-supported"));
    var source=required(from,DAV,"scope");
    structural(source);
    if(children(source).size()!=2||!is(children(source).getFirst(),DAV,"href")
        ||children(source).stream().anyMatch(e->!children(e).isEmpty()))
      throw new DavException(403,d("search-scope-valid"));
    var href=scalarText(required(source,DAV,"href"));
    try{
      scope=files.path(href.isEmpty()?arbiter:URI.create(arbiter).resolve(href).toASCIIString());
    }catch(IllegalArgumentException|DavException badScope){
      throw new DavException(403,d("search-scope-valid"));
    }
    depth=switch(scalarText(required(source,DAV,"depth"))){
      case "0" -> 0;case "1" -> 1;case "infinity" -> 128;
      default -> throw new DavException(403,d("search-scope-valid"));
    };
    selection=child(query,DAV,"select");
    if(!schema){
      if(selection==null)throw invalid();
      var value=single(selection);
      structural(value);
      if(children(value).stream().anyMatch(e->!scalarText(e).isBlank()||!children(e).isEmpty()))throw invalid();
      if(!is(value,DAV,"prop")&&!is(value,DAV,"allprop"))throw invalid();
    }
    var where=child(query,DAV,"where");
    predicate=where==null?"TRUE":condition(single(where),0);
    var sort=child(query,DAV,"orderby");
    var keys=new ArrayList<String>();
    if(sort!=null){
      if(children(sort).isEmpty()||children(sort).size()>12)throw invalid();
      for(var order:children(sort)){
        structural(order);
        var parts=children(order);
        if(!is(order,DAV,"order")||parts.isEmpty()||parts.size()>2)throw invalid();
        sensitive(order);
        boolean desc=parts.size()==2&&is(parts.getLast(),DAV,"descending");
        if(parts.size()==2){
          structural(parts.getLast());
          if(!children(parts.getLast()).isEmpty())throw invalid();
        }
        if(!desc&&parts.size()==2&&!is(parts.getLast(),DAV,"ascending"))throw invalid();
        keys.add(FIELDS.get(field(parts.getFirst()))+(desc?" DESC NULLS LAST":" ASC NULLS FIRST"));
      }
    }
    keys.add("n.id");
    ordering=String.join(",",keys);
    var maximum=child(query,DAV,"limit");
    int selected=500;
    if(maximum!=null){
      var count=single(maximum);
      String digits=scalarText(count);
      if(!children(count).isEmpty()||!is(count,DAV,"nresults")||!digits.matches("[0-9]+"))throw invalid();
      selected=0;
      for(int i=0;i<digits.length();i++)selected=Math.min(500,selected*10+digits.charAt(i)-'0');
    }
    limit=selected;
  }

  private static void sensitive(Element op){
    if(op.hasAttribute("caseless")&&!"no".equals(op.getAttribute("caseless")))throw invalid();
  }

  private String condition(Element op,int level){
    if(level>24||++expressions>128||!DAV.equals(op.getNamespaceURI()))throw invalid();
    structural(op);
    String name=op.getLocalName();
    var args=children(op);
    if(name.equals("is-collection")&&args.isEmpty())return "n.folder";
    if(name.equals("not"))return "(NOT "+condition(single(op),level+1)+")";
    if(name.equals("and")||name.equals("or")){
      if(args.isEmpty())throw invalid();
      var terms=args.stream().map(term->condition(term,level+1)).toList();
      return "("+String.join(name.equals("and")?" AND ":" OR ",terms)+")";
    }
    if(name.equals("is-defined"))return defined(single(op));
    if(!OPS.containsKey(name)||args.size()!=2||!is(args.getLast(),DAV,"literal"))throw invalid();
    if(!children(args.getLast()).isEmpty())throw invalid();
    sensitive(op);
    var property=field(args.getFirst());
    var literal=scalarText(args.getLast());
    if(name.equals("like")&&(!property.equals("displayname")&&!property.equals("getcontenttype")
        &&!property.equals("getetag")))throw invalid();
    if(name.equals("like")){
      for(int i=0;i<literal.length();i++){
        if(literal.charAt(i)=='\\'&&(++i>=literal.length()||"%_\\".indexOf(literal.charAt(i))<0))throw invalid();
      }
    }
    try{
      values.add(switch(property){
        case "getcontentlength" -> {
          if(!literal.matches("[0-9]{1,19}"))throw invalid();
          yield Long.parseLong(literal);
        }
        case "creationdate","getlastmodified" -> OffsetDateTime.parse(literal);
        default -> literal;
      });
    }catch(NumberFormatException|java.time.DateTimeException malformed){throw invalid();}
    return "("+FIELDS.get(property)+" "+OPS.get(name)+" ?)";
  }

  private String defined(Element prop) {
    if (!is(prop, DAV, "prop")) throw invalid();
    var item = single(prop);
    if (!children(item).isEmpty() || !scalarText(item).isBlank()) throw invalid();
    var key = name(item);
    if (key.equals(d("creationdate"))) return "(n.born_at IS NOT NULL)";
    boolean folder = FileProperties.live(true).contains(key);
    boolean file = FileProperties.live(false).contains(key);
    if (folder || file) return folder && file ? "TRUE" : folder ? "n.folder" : "(NOT n.folder)";
    if (DAV.equals(key.getNamespaceURI())) return "FALSE";
    // XPath stays fixed. Namespaces and local names are ordinary JDBC values.
    values.add(key.getNamespaceURI());
    values.add(key.getLocalPart());
    return """
        EXISTS (SELECT FROM XMLTABLE('/*/*'
            PASSING xmlparse(document COALESCE(convert_from(n.dead,'UTF8'),'<prop/>'))
            COLUMNS uri text PATH 'namespace-uri(.)', local_name text PATH 'local-name(.)') AS p
            WHERE p.uri=? AND p.local_name=?)
        """;
  }

  static void describe(Element response){
    var schema=add(add(response,d("query-schema")),d("basicsearchschema"));
    var properties=add(schema,d("properties"));
    for(var name:new TreeSet<>(FIELDS.keySet())){
      var prop=add(properties,d("propdesc"));
      add(add(prop,d("prop")),d(name));
      var type = switch(name) {
        case "getcontentlength" -> "unsignedLong";
        case "creationdate","getlastmodified" -> "dateTime";
        default -> "string";
      };
      add(add(prop,d("datatype")),new javax.xml.namespace.QName("http://www.w3.org/2001/XMLSchema",type));
      for(var attr:List.of("searchable","selectable","sortable"))add(prop,d(attr));
    }
    var others=add(properties,d("propdesc"));
    add(others,d("any-other-property"));add(others,d("selectable"));
    var op=add(add(schema,d("operators")),d("opdesc"));
    add(op,d("like"));add(op,d("operand-property"));add(op,d("operand-literal"));
  }
}
