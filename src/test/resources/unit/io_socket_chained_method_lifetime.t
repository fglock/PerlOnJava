use strict;
use warnings;
use IO::Socket;
use Socket qw(PF_INET SOCK_DGRAM IPPROTO_UDP INADDR_LOOPBACK sockaddr_in);
use Test::More tests => 6;

my $separate = IO::Socket->new;
my $configured = $separate->socket(PF_INET, SOCK_DGRAM, IPPROTO_UDP);
ok(defined fileno($configured), 'a separately held invocant retains its handle');
close $configured;

sub open_and_return_argument {
    socket($_[0], PF_INET, SOCK_DGRAM, IPPROTO_UDP) or die "socket: $!";
    $_[0];
}
my $direct = open_and_return_argument(IO::Socket->new);
ok(defined fileno($direct), 'returning the argument directly retains its socket');
close $direct;

my $chained = IO::Socket->new()->socket(PF_INET, SOCK_DGRAM, IPPROTO_UDP);
isa_ok($chained, 'IO::Socket');
ok(defined fileno($chained), 'implicit scalar return retains the chained socket');
my $bound = bind($chained, sockaddr_in(0, INADDR_LOOPBACK));
ok($bound, 'the returned socket can be bound');
my $endpoint = $bound ? getsockname($chained) : undef;
undef $chained;

my $replacement = IO::Socket->new;
$replacement->socket(PF_INET, SOCK_DGRAM, IPPROTO_UDP)
    or die "replacement socket: $!";
ok(defined($endpoint) && bind($replacement, $endpoint),
    'dropping the returned value releases its endpoint');
close $replacement;
