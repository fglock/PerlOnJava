use strict;
use warnings;
use Test::More;

BEGIN {
    eval { require XML::LibXML; XML::LibXML->import; 1 }
        or plan skip_all => 'XML::LibXML is not installed';
}

my $doc = XML::LibXML->load_xml(string => '<response><reqn>1</reqn></response>');
my $missing = $doc->findvalue('/response/retval');
is($missing, '', 'findvalue returns an empty string when no nodes match');
ok(!$missing, 'a missing optional value is false in Perl');

my $invalid = eval { $doc->findnodes('foo[name>]'); 1 };
ok(!$invalid, 'invalid XPath fails');
like($@, qr/XPath error\s*:\s*Invalid expression/i,
    'invalid XPath reports the XML::LibXML diagnostic');

my $built_doc = XML::LibXML::Document->new('1.0', 'UTF-8');
my $built = $built_doc->createElement('item');
$built_doc->setDocumentElement($built);
$built->setAttribute(name => 'first');
$built->setAttribute(exec => 'run');
$built->setAttribute(modified => 'today');
$built->setAttribute(count => '1');
$built->setAttribute(id => 'entry');
like($built_doc->toString(0),
    qr/<item name="first" exec="run" modified="today" count="1" id="entry"\/>/,
    'ordinary serialization preserves programmatic attribute insertion order');
my $canonical = eval { $built->toStringC14N };
is($@, '', 'canonical serialization handles multiple ordinary attributes');
is($canonical,
    '<item count="1" exec="run" id="entry" modified="today" name="first"></item>',
    'canonical serialization sorts ordinary attributes');

my $source = XML::LibXML->load_xml(
    string => '<item name="first" exec="run" modified="today" count="1" id="entry"/>'
)->documentElement;
my $rebuilt_doc = XML::LibXML::Document->new('1.0', 'UTF-8');
my $rebuilt = $rebuilt_doc->createElement('item');
$rebuilt_doc->setDocumentElement($rebuilt);
for my $name (qw(name exec modified count id)) {
    $rebuilt->setAttribute($name, $source->getAttribute($name));
}
like($rebuilt_doc->toString(0),
    qr/<item name="first" exec="run" modified="today" count="1" id="entry"\/>/,
    'a rebuilt element preserves the order in which attributes are set');

my $ns_order_doc = XML::LibXML::Document->new('1.0', 'UTF-8');
my $ns_order_root = $ns_order_doc->createElement('xbel');
$ns_order_doc->setDocumentElement($ns_order_root);
$ns_order_root->setAttribute(version => '1.0');
$ns_order_root->setAttribute(
    'xmlns:bookmark', 'http://www.freedesktop.org/standards/desktop-bookmarks'
);
$ns_order_root->setAttribute(
    'xmlns:mime', 'http://www.freedesktop.org/standards/shared-mime-info'
);
like($ns_order_doc->toString(0),
    qr/<xbel xmlns:bookmark="[^"]+" xmlns:mime="[^"]+" version="1\.0"\/>/,
    'namespace declarations serialize before ordinary attributes');

my $cdata_doc = XML::LibXML::Document->new;
my $cdata_root = $cdata_doc->createElement('root');
$cdata_doc->setDocumentElement($cdata_root);
$cdata_root->appendChild($cdata_doc->createCDATASection('text'));
my $cdata_xml = $cdata_doc->toString;
like($cdata_xml, qr/<!\[CDATA\[text\]\]>/, 'serialization retains the CDATA section');
my $reparsed = XML::LibXML->load_xml(string => $cdata_xml);
is($reparsed->documentElement->firstChild->nodeType, 4,
    'reparsing retains the CDATA node type');

my $ns_doc = XML::LibXML->load_xml(
    string => '<Description xmlns="http://a9.com/-/spec/opensearch/1.1/"/>'
);
is($ns_doc->documentElement->getNamespace->value,
    'http://a9.com/-/spec/opensearch/1.1/',
    'getNamespace returns the element namespace');
my $plain_doc = XML::LibXML->load_xml(string => '<Description/>');
ok(!defined $plain_doc->documentElement->getNamespace,
    'getNamespace returns undef for an unnamespaced element');

done_testing;
