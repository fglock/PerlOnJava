use strict;
use warnings;
use Test::More;
use HTTP::Cookies;

{
    package CookieScanMetadataResponse;
    sub new { bless { cookies => [@_[1 .. $#_]] }, $_[0] }
    sub header { $_[1] eq 'Set-Cookie' ? @{$_[0]{cookies}} : () }
    sub _header { shift->header(@_) }
    sub request { $_[0] }
    sub uri { $_[0] }
    sub host { 'example.test' }
    sub port { 80 }
    sub path { '/' }
}

my $response = CookieScanMetadataResponse->new(
    'absent=value',
    'present=value; Path=/; Secure',
    'pathonly=value; Path=/',
    'false=value; Secure=0',
);
my $jar = HTTP::Cookies->new;
$jar->extract_cookies($response);
my %metadata;
$jar->scan(sub { $metadata{$_[1]} = [@_[3, 6, 7]] });

is_deeply($metadata{absent}, ['/', undef, undef], 'omitted path and Secure markers stay undefined');
is_deeply($metadata{present}, ['/', 1, 1], 'explicit path and Secure markers are retained');
is_deeply($metadata{pathonly}, ['/', 1, undef], 'the path and Secure markers are independent');
is_deeply($metadata{false}, ['/', undef, '0'], 'an explicit zero Secure value remains defined');

done_testing();
