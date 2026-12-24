use strict;
use warnings;
use Test::More tests => 1;
use XML::LibXML;

my $xml = q{<!DOCTYPE r [<!ENTITY eacute "&#233;">]><r>abcd&eacute;fghij</r>};
my $parser = XML::LibXML->new(expand_entities => 0);
my $document = $parser->parse_string($xml);

is($document->documentElement->textContent, "abcd\x{e9}fghij",
    'textContent includes declared entity replacement text when expansion is disabled');
