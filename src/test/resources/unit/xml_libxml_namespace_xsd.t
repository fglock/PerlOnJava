use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);
use XML::LibXML;

my $default_namespace = XML::LibXML::Namespace->new('urn:example:default');
my $prefixed_namespace = XML::LibXML::Namespace->new('urn:example:prefixed', 'ex');

ok(!defined $default_namespace->getLocalName(), 'default namespace has no local prefix');
is($prefixed_namespace->getLocalName(), 'ex', 'prefixed namespace reports its prefix');
ok(!defined $default_namespace->declaredPrefix(), 'default namespace has no declared prefix');
is($prefixed_namespace->declaredPrefix(), 'ex', 'declared prefix is retained');

my $schema_text = <<'XSD';
<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
  <xs:element name="item">
    <xs:complexType>
      <xs:sequence>
        <xs:element name="name" type="xs:string"/>
        <xs:element name="count" type="xs:positiveInteger"/>
      </xs:sequence>
    </xs:complexType>
  </xs:element>
</xs:schema>
XSD

my $schema = XML::LibXML::Schema->new(string => $schema_text);
ok($schema, 'XML Schema compiles from a string');

my ($schema_fh, $schema_path) = tempfile();
print {$schema_fh} $schema_text;
close $schema_fh or die "cannot close schema fixture: $!";
my $location_schema = XML::LibXML::Schema->new(location => $schema_path);
ok($location_schema, 'XML Schema compiles from a location');

my $parser = XML::LibXML->new();
my $valid = $parser->parse_string('<item><name>Widget</name><count>2</count></item>');
is($schema->validate($valid), 0, 'valid document passes XML Schema validation');

my $invalid = $parser->parse_string('<item><name>Widget</name><count>0</count></item>');
my $validation_error = eval { $schema->validate($invalid); 1 } ? '' : $@;
like($validation_error, qr/(?:positiveInteger|positive integer|facet)/i,
    'invalid document reports the XML Schema validation error');

done_testing();
