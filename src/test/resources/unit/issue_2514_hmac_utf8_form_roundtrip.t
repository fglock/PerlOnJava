use strict;
use warnings;
use utf8;
use Test::More tests => 2;
use Digest::SHA qw(hmac_sha1_hex);
use JSON::PP qw(encode_json decode_json);
use URI;
use URI::Escape qw(uri_unescape);

my $body = 'マイゲンゴde日本語';
my $signature = hmac_sha1_hex('1798149960', 'priv');
ok(!utf8::is_utf8($signature), 'HMAC hex digest is an unflagged byte string');

my $data = encode_json({ job => { body_src => $body } });
my $uri = URI->new('http://example.test/');
$uri->query_form({ api_sig => $signature, data => $data });
my %params = URI->new('http://example.test/?' . $uri->query)->query_form;
my $decoded = decode_json(uri_unescape($params{data}));
is($decoded->{job}{body_src}, $body, 'UTF-8 JSON survives form encoding with an HMAC signature');
