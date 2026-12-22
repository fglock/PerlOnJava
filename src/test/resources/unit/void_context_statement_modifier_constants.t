use strict;
use warnings;
use Test::More tests => 2;

my @warnings;
my $source = <<'PERL';
use warnings;
my $index = 0;
1 if 0;
1 unless 1;
1 while $index++ < 1;
1 until $index++ > 2;
1 for 1;
1 foreach 1;
PERL

my $result;
{
    local $SIG{__WARN__} = sub { push @warnings, shift };
    $result = eval $source;
}
ok(!$@, 'constant expressions in statement modifiers compile');
is_deeply(\@warnings, [],
    'constant statement-modifier bodies do not warn in void context');
