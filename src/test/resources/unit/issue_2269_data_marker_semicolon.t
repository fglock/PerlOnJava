use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

sub run_source {
    my ($source) = @_;
    my ($script, $path) = tempfile();
    binmode $script;
    print {$script} $source;
    close $script or die "close child script: $!";
    open my $child, '-|', $^X, $path or die "run child: $!";
    my $output = do { local $/; <$child> };
    close $child;
    unlink $path or die "unlink child script: $!";
    return $output;
}

my $line = <DATA>;
is($line, "payload\n", 'semicolon-terminated __DATA__ starts the data section');

is(run_source(<<'PROGRAM'), "payload\n", '__DATA__; accepts a trailing comment');
print <DATA>;
__DATA__; # trailing comment
payload
PROGRAM

my $prefix = "use strict;\nuse warnings;\nprint tell(DATA), \"\\n\";\n"
        . "print unpack(\"H*\", <DATA>), \"\\n\";\n";
my $source = $prefix . "__DATA__; # trailing comment\n\xFF\n";
my $expected_offset = length($prefix . "__DATA__; # trailing comment\n");
is(run_source($source), "$expected_offset\nff0a\n",
    'file-backed DATA keeps the initial byte offset and raw payload bytes');

done_testing();

__DATA__;
payload
