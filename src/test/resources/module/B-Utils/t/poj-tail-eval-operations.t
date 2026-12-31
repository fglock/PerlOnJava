use strict;
use warnings;
use B::Utils::OP qw(parent_op return_op);
use Test::More;

my @observed;
sub capture {
    my $parent = parent_op(0);
    my $resumption = return_op(0);
    push @observed, [ref($parent), $parent->name, $resumption->name];
    return 'x';
}
sub tail { goto &capture }
sub suffix { '!' }
sub tail_expression { return tail() . suffix() }
sub eval_block { return eval { capture() . suffix() } }
sub eval_string { return eval q{capture() . suffix()} }

for my $case ([tail => \&tail_expression], [block => \&eval_block], [string => \&eval_string]) {
    my ($mode, $code) = @$case;
    my $value = eval { $code->() };
    is($value, 'x!', "$mode executes the captured call") or diag $@;
    my ($parent_class, $parent_name, $resumption_name) = @{ shift @observed || [] };
    is($parent_class, 'B::COP', "$mode parent is the caller statement COP");
    is($parent_name, 'nextstate', "$mode parent names the caller statement op");
    is($resumption_name, 'pushmark', "$mode resumes at the next call's argument frame");
}

done_testing;
