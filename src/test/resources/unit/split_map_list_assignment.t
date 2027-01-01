use strict;
use warnings;
use Test::More;

{
    my ($p, $v) = map { $_ } split(/=/, 'a=');
    is($p, 'a', 'map split first element is key');
    ok(!defined($v), 'map split does not inherit list-assignment limit for trailing empty field');
}

{
    my ($p, $v) = split(/=/, 'a=');
    is($p, 'a', 'direct list-assignment split first element is key');
    is($v, '', 'direct list-assignment split preserves trailing empty field');
}

{
    my ($p, $v) = (split(/=/, 'a='));
    is($p, 'a', 'parenthesized list-assignment split first element is key');
    is($v, '', 'parenthesized list-assignment split preserves trailing empty field');
}

{
    sub query_params_sim {
        my ($val) = @_;
        my $params = (ref $val) ? [ @$val ] :
                     (defined $val) ? [ $val ] : [];
        return (wantarray) ? @$params : $params;
    }

    my ($k, $v) = map { $_ } split(/=/, 'a=');
    my @got = query_params_sim($v);
    is(scalar(@got), 0, 'empty list-context return after map split yields 0 elements');
}

done_testing();
