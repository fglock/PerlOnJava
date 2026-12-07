#!/usr/bin/env perl
use strict;
use warnings;
use utf8;

use Encode qw(encode decode);
use JSON::PP ();
use Test::More;

sub ensure_scalar {
    my ($value) = @_;
    return $value if !defined($value) || utf8::is_utf8($value);
    return $value if $value !~ /[\x80-\xFF]/;
    return decode('UTF-8', $value);
}

sub ensure_characters {
    my ($entity) = @_;
    return ensure_scalar($entity) if !ref($entity);
    if (ref($entity) eq 'HASH') {
        my %ret;
        for my $key (keys %{$entity}) {
            $ret{ensure_scalar($key)} = ensure_characters($entity->{$key});
        }
        return \%ret;
    }
    if (ref($entity) eq 'ARRAY') {
        return [map { ensure_characters($_) } @{$entity}];
    }
    return $entity;
}

sub serialize_entity {
    my ($entity) = @_;
    return JSON::PP->new->canonical->utf8->encode(ensure_characters($entity));
}

# Keep the byte escapes in a hash literal: this is how Dancer2's GH #1863
# regression constructs the input whose keys it normalizes for JSON output.
my $entity = { "caf\xc3\xa9" => ["na\xc3\xafve"] };
my $first = serialize_entity($entity);
my $second = serialize_entity($entity);
is($second, $first, 'serializing the same byte-key hash twice is stable');
is(unpack('H*', $first), '7b22636166c3a9223a5b226e61c3af7665225d7d',
    'serialized key and value retain their exact UTF-8 output octets');
is($entity->{"caf\xc3\xa9"}[0], "na\xc3\xafve", 'serialization preserves the caller value');
ok(!utf8::is_utf8($entity->{"caf\xc3\xa9"}[0]), 'serialization does not decode the caller value in place');
my ($enumerated_byte_key) = keys %{$entity};
ok(!utf8::is_utf8($enumerated_byte_key), 'a byte key remains unflagged when enumerated');

# A byte key and a character key with the same displayed text remain distinct
# hash entries until the serializer decodes their key scalars.
my $character_key = "\x{1f600}";
my $byte_key = "\xf0\x9f\x98\x80";
my $mixed = {
    $byte_key => 'byte key',
    $character_key => 'character key',
};
my %observed;
while (my ($key, $value) = each %{$mixed}) {
    my $copy = $key;
    $observed{$value} = utf8::is_utf8($copy) ? 'character' : 'byte';
}
is($observed{'byte key'}, 'byte', 'iteration and scalar copying preserve the byte-key flag');
is($observed{'character key'}, 'character', 'iteration and scalar copying preserve the character-key flag');

my $decoded_key = decode('UTF-8', $byte_key);
my $reinserted = {$decoded_key => 'reinserted'};
my ($reinserted_key) = keys %{$reinserted};
ok(utf8::is_utf8($reinserted_key), 'a decoded key remains a character key after reinsertion');
is(unpack('H*', encode('UTF-8', $reinserted_key)), 'f09f9880',
    'reinserting a decoded key preserves its UTF-8 octets');
ok(!utf8::is_utf8($byte_key), 'normalization leaves the caller byte key unflagged');
ok(utf8::is_utf8($character_key), 'normalization leaves the caller character key flagged');

done_testing;
