use strict;
use warnings;
use FindBin;
use Plack::Handler::Netty;
use Plack::Util;

my $port = $ENV{DANCER2_PORT} || 5098;
my $app = Plack::Util::load_psgi("$FindBin::Bin/app.psgi");
my $handler = Plack::Handler::Netty->new(
    host => '127.0.0.1',
    port => $port,
);

$handler->run($app);
