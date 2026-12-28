use strict;
use warnings;
use Test::More tests => 10;

use Config ();
use File::Path qw(make_path);
use File::Spec ();
use File::Temp qw(tempdir);
use XML::Parser ();
use XML::LibXML::SAX::Parser ();
use XML::SAX::ParserFactory ();

{
    package Local::SAXHandler;

    sub new { bless { elements => [], text => '' }, shift }

    sub start_element {
        my ($self, $event) = @_;
        push @{ $self->{elements} }, [ $event->{LocalName}, $event->{NamespaceURI} // '' ];
    }

    sub characters {
        my ($self, $event) = @_;
        $self->{text} .= $event->{Data};
    }
}

{
    my $site = tempdir(CLEANUP => 1);
    my $config = { %Config::Config, installsitelib => $site };
    local *Config::Config = $config;
    local $INC{'XML/SAX.pm'} = $INC{'XML/SAX.pm'};
    my $registry_dir = File::Spec->catdir($site, 'XML', 'SAX');
    my $registry = File::Spec->catfile($registry_dir, 'ParserDetails.ini');
    if ($INC{'XML/SAX.pm'} !~ /\A(?:jar:|jar-resource:)/) {
        $INC{'XML/SAX.pm'} = File::Spec->catfile($site, 'XML', 'SAX.pm');
        make_path($registry_dir);
        open my $fh, '>', $registry or die "Cannot write $registry: $!";
        print {$fh} "[XML::SAX::PurePerl]\nhttp://xml.org/sax/features/namespaces = 1\n";
        close $fh or die "Cannot close $registry: $!";
    }

    XML::SAX->load_parsers;
    is_deeply([map { $_->{Name} } @{ XML::SAX->parsers }],
        ['XML::SAX::PurePerl'], 'registry reads the default parser');
    XML::SAX->add_parser('XML::LibXML::SAX::Parser')->save_parsers;
    ok(-f $registry, 'registration saves to the writable library');
    XML::SAX->load_parsers;
    is_deeply([map { $_->{Name} } @{ XML::SAX->parsers }],
        ['XML::SAX::PurePerl', 'XML::LibXML::SAX::Parser'],
        'reload keeps the existing parser and its new neighbor');
    XML::SAX->remove_parser('XML::LibXML::SAX::Parser')->save_parsers;
    XML::SAX->load_parsers;
    is_deeply([map { $_->{Name} } @{ XML::SAX->parsers }],
        ['XML::SAX::PurePerl'], 'reload reflects deregistration');
}

for my $case (
    ['XML::LibXML::SAX::Parser', '<root>sample</root>', ''],
    ['XML::SAX::PurePerl', '<p:root xmlns:p="urn:test">sample</p:root>', 'urn:test'],
) {
    my ($backend, $source, $namespace) = @$case;
    local $XML::SAX::ParserPackage = $backend;
    my $handler = Local::SAXHandler->new;
    my $parser = XML::SAX::ParserFactory->parser(Handler => $handler);
    isa_ok($parser, $backend);
    $parser->parse_string($source);
    is_deeply($handler->{elements}, [['root', $namespace]], "$backend emits the element");
    is($handler->{text}, 'sample', "$backend emits the element text");
}
