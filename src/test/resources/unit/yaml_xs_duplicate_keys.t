use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More tests => 6;
use YAML::XS qw(Load LoadFile);

my $yaml = "key: 1\nkey: 2\n";
my ($fh, $file) = tempfile(UNLINK => 1);
print {$fh} $yaml or die "write $file: $!";
close $fh or die "close $file: $!";

is_deeply(Load($yaml), { key => 2 }, 'Load keeps the last value by default');
is_deeply(LoadFile($file), { key => 2 }, 'LoadFile keeps the last value by default');

{
    local $YAML::XS::ForbidDuplicateKeys = 1;
    eval { Load($yaml) };
    like($@, qr/duplicate key/i, 'Load rejects duplicates in strict mode');
    eval { LoadFile($file) };
    like($@, qr/duplicate key/i, 'LoadFile rejects duplicates in strict mode');
}

is_deeply(Load($yaml), { key => 2 }, 'Load restores permissive behavior');
is_deeply(LoadFile($file), { key => 2 }, 'LoadFile restores permissive behavior');
