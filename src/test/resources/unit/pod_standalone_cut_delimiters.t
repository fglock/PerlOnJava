use strict;
use warnings;
use Test::More tests => 1;

my $executed = 0;

=cut
$executed++;
die 'Perl-looking POD content executed';
=cut

is($executed, 0, 'content between standalone =cut delimiters is POD');
