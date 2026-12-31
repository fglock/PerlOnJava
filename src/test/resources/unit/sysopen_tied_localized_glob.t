use strict;
use warnings;
use Fcntl qw(O_RDWR O_TRUNC);
use File::Temp qw(tempfile);
use Scalar::Util qw(refaddr);
use Test::More;
use Tie::Handle;

{
    package LocalTiedFile;
    use parent 'Tie::StdHandle';
    sub self { $_[0] }
}

my ($temp, $path) = tempfile(UNLINK => 1);
close $temp or die "close temporary file: $!";
tie *FILE, 'LocalTiedFile' or die "tie: $!";

my $object = tied *FILE;
my $address = refaddr($object);

ok(sysopen($object, $path, O_RDWR | O_TRUNC), 'sysopen accepts a blessed glob reference');
is(ref($object), 'LocalTiedFile', 'sysopen preserves the class of a localized glob reference');
is(refaddr($object), $address, 'sysopen keeps the original glob referent');
my $descriptor = eval { $object->FILENO };
ok(defined($descriptor), 'FILENO method still resolves after sysopen') or diag($@);
is(fileno(FILE), $descriptor, 'FILENO on the tied handle uses the installed descriptor');

ok(sysopen($object->self, $path, O_RDWR | O_TRUNC), 'sysopen accepts a returned glob reference');
ok(print(FILE "payload\n"), 'print through the tied handle writes to the reopened glob');
ok(seek(FILE, 0, 0), 'seek through the tied handle reaches the reopened glob');
is(scalar <FILE>, "payload\n", 'readline through the tied handle reads the written data');

my $reopened = eval { $object->OPEN('<', $path) };
ok($reopened, 'OPEN can call FILENO and reopen the same tied glob') or diag($@);
is(scalar <FILE>, "payload\n", 'reading through the reopened tied handle still works');
ok(close(FILE), 'close the tied handle');
undef $object;
untie *FILE;
done_testing;
