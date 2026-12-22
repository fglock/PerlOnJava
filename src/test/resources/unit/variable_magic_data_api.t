use strict;
use warnings;
use Test::More;
use Variable::Magic qw(wizard cast getdata dispell);

my $constructor_calls = 0;
my $wiz = wizard(data => sub {
    my ($variable, $label) = @_;
    $constructor_calls++;
    return [$label, $$variable];
});

my $value = 17;
ok(cast($value, $wiz, 'first'), 'cast attaches a wizard');
is($constructor_calls, 1, 'data constructor runs once');
is_deeply(getdata($value, $wiz), ['first', 17], 'getdata returns constructor data');

ok(cast($value, $wiz, 'ignored'), 'casting the same wizard twice succeeds');
is($constructor_calls, 1, 'duplicate cast does not rerun the data constructor');
is_deeply(getdata($value, $wiz), ['first', 17], 'duplicate cast preserves attached data');

my $other = 23;
is(scalar getdata($other, $wiz), undef, 'getdata is empty for an unattached variable');
ok(dispell($value, $wiz), 'dispell removes the wizard');
ok(!dispell($value, $wiz), 'dispell reports when no matching wizard remains');
is(scalar getdata($value, $wiz), undef, 'dispell clears attached data');

done_testing();
