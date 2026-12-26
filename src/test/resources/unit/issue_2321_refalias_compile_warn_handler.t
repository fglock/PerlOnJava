use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

my ($source_fh, $source_path) = tempfile(SUFFIX => '.pl', UNLINK => 1);
print {$source_fh} <<'PERL';
BEGIN { $SIG{__WARN__} = sub { print "HANDLED_WARNING\n" } }
use feature 'refaliasing';
my $value = 1;
my $alias;
\$alias = \$value;
PERL
close $source_fh or die "close temporary source: $!";

open my $child, '-|', $^X, '-c', $source_path
    or die "run syntax check child: $!";
my $output = do { local $/; <$child> // '' };
close $child;
is($? >> 8, 0, 'syntax check succeeds');
like($output, qr/HANDLED_WARNING/, 'refaliasing warning reaches the custom warning handler');

done_testing();
