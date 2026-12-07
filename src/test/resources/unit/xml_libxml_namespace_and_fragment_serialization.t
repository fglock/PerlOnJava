use strict;
use warnings;
use Test::More;

eval { require XML::LibXML; 1 } or plan skip_all => 'XML::LibXML is unavailable';
plan tests => 3;

my $document = XML::LibXML->load_xml(string => '<root/>');
my $attribute = eval {
    $document->createAttributeNS(
        'http://www.w3.org/1999/xhtml', 'xmlns:foo'
    );
};
is($@, '', 'createAttributeNS accepts an xmlns qualified name');
is(defined $attribute ? $attribute->nodeName : undef,
    'xmlns:foo', 'the namespace declaration name is preserved');

my $fragment = $document->createDocumentFragment;
my $element = $document->createElementNS(
    'http://www.w3.org/1999/xhtml', 'b'
);
$element->appendText('Hello');
$fragment->appendChild($element);
is(
    $fragment->toString,
    '<b xmlns="http://www.w3.org/1999/xhtml">Hello</b>',
    'fragment serialization has no added terminal newline',
);

