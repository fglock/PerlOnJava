use strict;
use warnings;
use Test::More;

sub untouched { return 17 }
sub read_slot { return $_[0] + $_[1] }
sub mutate_slot { $_[0] = 29; return $_[0] }
sub escape_args { return \@_ }
sub inspect_outer { package DB; () = caller(1); return $DB::args[0] }
sub outer { return inspect_outer() }
sub call_other { return untouched(@_) }

my ($a, $b) = (3, 4);
is(untouched($a), 17, 'unused argument does not alter return');
is(read_slot($a, $b), 7, 'argument reads materialize the active frame');
is(mutate_slot($a), 29, 'assignment through argument returns the new value');
is($a, 29, 'assignment through argument retains the caller alias');
my $saved = escape_args($a, $b);
$saved->[1] = 41;
is($b, 41, 'escaped argument array retains caller aliases');
is(outer($a), 29, 'caller inspection observes an outer argument frame');
is(call_other($a), 17, 'nested calls preserve argument values');

done_testing();
