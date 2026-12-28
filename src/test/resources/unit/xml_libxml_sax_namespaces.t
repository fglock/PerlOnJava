use strict;
use warnings;
use Test::More tests => 3;

use XML::LibXML ();
use XML::LibXML::SAX::Parser ();

{
    package Local::NamespaceHandler;

    sub new { bless {}, shift }

    sub start_prefix_mapping {
        my ($self, $event) = @_;
        $self->{prefixes}{$event->{Prefix}} = $event->{NamespaceURI};
    }

    sub start_element {
        my ($self, $event) = @_;
        $self->{element} = [@{$event}{qw(LocalName NamespaceURI)}];
    }
}

my $source = '<p:root xmlns:p="urn:test"/>';
my $document = XML::LibXML->load_xml(string => $source);
my ($declaration) = $document->documentElement->getNamespaces;
is($declaration->href, 'urn:test', 'namespace href returns the declared URI');

my $handler = Local::NamespaceHandler->new;
XML::LibXML::SAX::Parser->new(Handler => $handler)->parse_string($source);
is_deeply($handler->{prefixes}, {p => 'urn:test'}, 'SAX emits the prefix mapping');
is_deeply($handler->{element}, ['root', 'urn:test'], 'SAX emits the namespaced element');
