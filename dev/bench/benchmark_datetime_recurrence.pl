use strict;
use warnings;
use DateTime;
use DateTime::Event::Recurrence;
use B qw(svref_2object);
my $base = DateTime->new(year => 2009, month => 1, day => 1);
my $locale = $base->locale;
my $args = { duration => [[], [-1], [0], [0], [0]],
    level_unit => [qw(months_weekly weeks hours minutes seconds)],
    total_level => [undef, 1, 1, 1, 1], week_start_day => '1mo' };
sub refs { svref_2object($locale)->REFCNT }
print 'initial=', refs(), "\n";
for (1 .. 100) {
    my $v = DateTime::Event::Recurrence::_get_occurrence_by_index($base, 0, $args);
}
print 'final=', refs(), "\n";
