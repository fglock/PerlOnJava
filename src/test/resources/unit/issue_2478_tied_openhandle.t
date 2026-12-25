use strict;
use warnings;
use Scalar::Util qw(openhandle);
use Symbol qw(gensym);
use Test::More tests => 4;

{
    package Local::Handle;
    sub TIEHANDLE { bless {}, shift }
    sub CLOSE { 1 }
}

my $glob = gensym();
ok(!defined openhandle($glob), 'an unused glob is not open');
tie *$glob, 'Local::Handle';
is(openhandle($glob), $glob, 'openhandle returns the tied glob');
close $glob or die "close: $!";
is(openhandle($glob), $glob, 'an active tie remains a handle after CLOSE');
untie *$glob;
ok(!defined openhandle($glob), 'untie restores the unused glob');
