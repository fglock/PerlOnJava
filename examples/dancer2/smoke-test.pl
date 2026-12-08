use strict;
use warnings;
use FindBin;
use lib "$FindBin::Bin/lib";
use HTTP::Request::Common qw(GET);
use Plack::Test;
use Plack::Util;
use Test::More;

my $app = Plack::Util::load_psgi("$FindBin::Bin/app.psgi");
my $test = Plack::Test->create($app);

my $hello = $test->request(GET('http://localhost/'));
is($hello->code, 200, 'greeting route returns HTTP 200');
is($hello->content, 'Hello from Dancer2 on PerlOnJava!', 'greeting route returns its text');

my $named = $test->request(GET('http://localhost/hello/perl'));
is($named->code, 200, 'named route returns HTTP 200');
is($named->content, 'Hello, perl!', 'named route returns its route parameter');

done_testing;
