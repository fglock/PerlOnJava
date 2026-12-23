use strict;
use warnings;
use Test::More;

sub capture_arguments { @_ }
my @arguments = capture_arguments(%!);
ok(ref(\@arguments) eq 'ARRAY', 'punctuation hash expands as call argument list');

done_testing;
