use strict;
use warnings;
use Test::More;
use FileHandle;

# File::MMagic creates a FileHandle wrapper around its package DATA handle for
# each detector instance, then seeks back to the saved magic-table position.
my $magic_table_start = tell DATA;

sub detect_archive_type {
    my ($signature) = @_;
    my $fh = *main::DATA{IO};
    bless $fh, 'FileHandle' if ref $fh ne 'FileHandle';
    $fh->seek($magic_table_start, 0) or die "seek magic table: $!";
    while (my $line = <$fh>) {
        chomp $line;
        my ($type, $magic) = split /\s+/, $line, 2;
        return $type if $magic eq $signature;
    }
    return;
}

my @archives = (
    [ '1f8b', 'application/x-gzip' ],
    [ '504b', 'application/x-zip' ],
    [ '7573', 'application/x-tar' ],
);

for my $archive (@archives) {
    my ($signature, $expected) = @$archive;
    is(detect_archive_type($signature), $expected,
        'a new detector can find signatures after earlier package DATA entries');
}

done_testing;

__DATA__
application/x-gzip 1f8b
application/x-zip 504b
application/x-tar 7573
