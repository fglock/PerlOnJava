use strict;
use warnings;
use Test::More;

our $HAVE_DANCER2;
BEGIN {
    $HAVE_DANCER2 = eval {
        require Dancer2;
        require Plack::Test;
        require HTTP::Request::Common;
        1;
    } ? 1 : 0;
    unshift @INC, 'src/test/resources/unit/lib';
}

plan skip_all => 'Dancer2 test dependencies are not installed'
    unless $HAVE_DANCER2;

require Issue2341::DelayedIoApp;
no warnings 'once';
$Issue2341::DelayedIoApp::SOURCE_PATH = __FILE__;

my $test = Plack::Test->create(Issue2341::DelayedIoApp->to_app);
my $response = $test->request(
    HTTP::Request::Common::GET('http://localhost/')
);

ok($response->is_success, 'delayed responder returns a successful response');

open my $expected_fh, '<', __FILE__ or die "open " . __FILE__ . ": $!";
my $expected = do { local $/; <$expected_fh> };
close $expected_fh;
is($response->content, $expected, 'delayed response retains and reads the captured handle');

done_testing;
