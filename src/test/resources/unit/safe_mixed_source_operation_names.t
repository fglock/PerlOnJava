use strict;
use warnings;
use Safe;
use Test::More;

my $safe = Safe->new;

sub check_value {
    my ($source, $expected, $name, $compartment) = @_;
    my $value = ($compartment // $safe)->reval($source);
    is($@, '', "$name compiles");
    is_deeply($value, $expected, "$name produces the expected result");
}

check_value(<<'SOURCE', 42, 'a comment in mixed source');
my $number = 20;
# The words open and chdir are just documentation.
$number + 22;
SOURCE

check_value(<<'SOURCE', 'The label is open', 'ordinary scalar interpolation');
my $label = 'open';
"The label is $label";
SOURCE

check_value(<<'SOURCE', 'brace } and open', 'a non-interpolating quote operator');
my $label = q{brace \} and open};
$label;
SOURCE

check_value(<<'SOURCE', 'brace } and open', 'an interpolating quote operator');
my $label = 'open';
qq{brace \} and $label};
SOURCE

check_value(<<'SOURCE', "quote \" and chdir", 'an escaped double quote in mixed source');
my $label = "quote \" and chdir";
$label;
SOURCE

my $checksum = {
    'File-chmod-0.42.tar.gz' => {
        'cpan_path' => 'X/XE/XENO',
        'note' => 'open and chdir are words here',
    },
};
check_value(<<'SOURCE', $checksum, 'checksum-like data assigned to a lexical');
my $record = {
    'File-chmod-0.42.tar.gz' => {
        'cpan_path' => 'X/XE/XENO',
        'note' => 'open and chdir are words here',
    },
};
$record;
SOURCE

for my $case (
    ['chmod', q{my $label = 'chmod'; sub { chmod 0, 'safe-test-nonexistent' };}],
    ['chdir', q{my $label = 'chdir'; sub { chdir '.' };}],
    ['open', q{my $label = 'open'; sub { open my $fh, '<', 'safe-test-nonexistent' };}],
) {
    my ($name, $code) = @$case;
    my $value = $safe->reval($code);
    ok(!defined $value, "an actual $name operation in mixed code is denied");
    like($@, qr/\Q$name\E.*trapped by operation mask/i, "the $name denial is reported");
}

my $interpolation = $safe->reval(<<'SOURCE');
my $text = "directory: ${\(chdir '.')}";
$text;
SOURCE
ok(!defined $interpolation, 'an operation inside interpolated code is denied');
like($@, qr/chdir.*trapped by operation mask/i, 'the interpolation denial is reported');

my $replacement = $safe->reval(<<'SOURCE');
sub {
    my $text = 'label';
    $text =~ s/label/chdir('.')/e;
}
SOURCE
ok(!defined $replacement, 'an operation inside an evaluated replacement is denied');
like($@, qr/chdir.*trapped by operation mask/i, 'the replacement denial is reported');

my $stat_safe = Safe->new;
$stat_safe->deny('stat');
check_value(<<'SOURCE', 'BSD-stat-1.33.tar.gz', 'a metadata filename containing stat', $stat_safe);
my $filename = 'BSD-stat-1.33.tar.gz';
$filename;
SOURCE
my $stat_code = $stat_safe->reval(q{sub { stat '.' }});
ok(!defined $stat_code, 'an explicitly denied stat operation remains blocked');
like($@, qr/stat.*trapped by operation mask/i, 'the stat denial is reported');

done_testing();
