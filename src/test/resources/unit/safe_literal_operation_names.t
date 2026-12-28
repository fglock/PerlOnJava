use strict;
use warnings;
use Safe;
use Test::More;

my $safe = Safe->new;

my $single = $safe->reval(q{'a \'quote\' about chdir'});
is($@, '', 'the operation mask permits a single-quoted literal');
is($single, "a 'quote' about chdir", 'single-quote escapes remain intact');

my $double = $safe->reval(q{"a \"quote\" about open and \$stat"});
is($@, '', 'the operation mask permits a non-interpolated double-quoted literal');
is($double, 'a "quote" about open and $stat', 'double-quote escapes remain intact');

my $checksum = $safe->reval(<<'CHECKSUMS');
0&&<<''; # clear-signed checksum metadata
-----BEGIN PGP SIGNED MESSAGE-----
Hash: SHA512

# A comment mentioning chmod, open and stat.
$cksum = {
    'BSD-stat-1.33.tar.gz' => {
        'cpan_path' => 'D/DA/DANKOGAI',
        'note' => 'chdir and open are ordinary text',
        'size' => 4177,
    },
};
__END__
-----BEGIN PGP SIGNATURE-----
literal footer with open
-----END PGP SIGNATURE-----
CHECKSUMS
is($@, '', 'CPAN-style checksum metadata compiles with the default mask');
is_deeply($checksum, {
    'BSD-stat-1.33.tar.gz' => {
        cpan_path => 'D/DA/DANKOGAI',
        note => 'chdir and open are ordinary text',
        size => 4177,
    },
}, 'the checksum record keeps its operation-name text and numeric data');

for my $op (['chdir', q{sub { chdir '.' }}], ['open', q{sub { open my $fh, '<', 'file' }}]) {
    my ($name, $code) = @$op;
    my $value = $safe->reval($code);
    ok(!defined $value, "an actual $name operation is denied");
    like($@, qr/\Q$name\E.*trapped by operation mask/i, "the $name denial is reported");
}

done_testing();
