use strict;
use warnings;
use Test::More;

use Fcntl qw(:mode);

my $directory_mode = 0040755;
is(S_IFMT($directory_mode), 0040000,
    'S_IFMT accepts a mode and returns its file type bits');
is(S_IFMT(), 0170000, 'S_IFMT without an argument returns the mask');

done_testing();
