use strict;
use warnings;
use Test::More tests => 2;

# A nested perl child must see JPERL_OPTS as the parent program set it, so a
# script can give a child a larger stack than the parent runs with.
my $depth = 40_000;
my $child_code = q{
    no warnings 'recursion';
    my $n = 0;
    sub recurse { $n++; recurse() if $n < $ARGV[0]; }
    eval { recurse(); 1 } or exit 2;
    exit($n == $ARGV[0] ? 0 : 3);
};

{
    local $ENV{JPERL_OPTS} = '-Xss512m';
    my $status = system($^X, '-e', $child_code, $depth);
    is($status, 0, 'child with JPERL_OPTS=-Xss512m recurses deeply');
}

{
    local $ENV{JPERL_OPTS} = '-Xss512m';
    my $out = `$^X -e 'print \$ENV{JPERL_OPTS}'`;
    is($out, '-Xss512m', 'child environment keeps JPERL_OPTS');
}
