use strict;
use warnings;
use Test::More;

eval { require XML::LibXML; 1 } or plan skip_all => 'XML::LibXML is unavailable';
require XML::LibXML::Devel;

plan tests => 6;

my $document = XML::LibXML->load_xml(string => '<root><child/></root>');
my $root = $document->documentElement;
my ($child) = $root->childNodes;

my $root_token = XML::LibXML::Devel::node_from_perl($root);
ok(defined $root_token, 'node_from_perl returns a node token');
XML::LibXML::Devel->import(qw(node_from_perl node_to_perl));
is(node_from_perl($root), $root_token, 'node bridge functions can be imported');
is(XML::LibXML::Devel::node_from_perl($root), $root_token,
    'node_from_perl returns a stable token for the same node');
isnt(XML::LibXML::Devel::node_from_perl($child), $root_token,
    'different nodes have different tokens');

my $restored = XML::LibXML::Devel::node_to_perl($root_token);
isa_ok($restored, 'XML::LibXML::Element', 'node_to_perl restores a Perl node');
is($restored->nodeName, 'root', 'restored node retains its identity and content');

