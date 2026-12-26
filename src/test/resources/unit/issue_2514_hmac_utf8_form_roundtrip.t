use strict;
use warnings;
use utf8;
use Test::More tests => 2;
use Digest::SHA qw(hmac_sha1_hex);
use JSON::PP qw(encode_json decode_json);

sub form_escape {
    my ($value) = @_;
    $value =~ s/([^A-Za-z0-9_.~-])/sprintf('%%%02X', ord($1))/ge;
    return $value;
}

sub form_unescape {
    my ($value) = @_;
    $value =~ tr/+/ /;
    $value =~ s/%([0-9A-Fa-f]{2})/chr(hex($1))/eg;
    return $value;
}

my $body = 'マイゲンゴde日本語';
my $signature = hmac_sha1_hex('1798149960', 'priv');
ok(!utf8::is_utf8($signature), 'HMAC hex digest is an unflagged byte string');

my $data = encode_json({ job => { body_src => $body } });
my $query = 'api_sig=' . form_escape($signature) . '&data=' . form_escape($data);
my %params = map {
    my ($key, $value) = split /=/, $_, 2;
    form_unescape($key) => form_unescape($value)
} split /&/, $query;
my $decoded = decode_json($params{data});
is($decoded->{job}{body_src}, $body, 'UTF-8 JSON survives form encoding with an HMAC signature');
