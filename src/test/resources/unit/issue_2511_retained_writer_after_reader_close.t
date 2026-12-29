use strict;
use warnings;
use Test::More;

my $path = "/tmp/poj-2511-unit-$$.txt";
open my $test_file, '>', $path or die "could not open output file: $!";
my @globals = ('@+');
my %exemptions;
my $carat_re = qr/\A [\$%]\^\w+ /xms;
my $numvars = @globals;
my $numcarats = 0;

sub print_generated {
    my ($test_file, $globals, $numvars, $numcarats) = @_;
    print {$test_file} <<"END_CODE";
# name fail non-local
# failures @{[$numvars - $numcarats]}
END_CODE
    for my $varname (@{$globals}) {
        next if $exemptions{$varname};
        next if $varname =~ m/ $carat_re /xms;
        print {$test_file} "$varname = ();\n";
    }
    return;
}

open my $reader, '<', $path or die "could not open reader: $!";
local $/;
my $contents = <$reader>;
close $reader or die "could not close reader: $!";

print_generated($test_file, \@globals, $numvars, $numcarats);
my $closed = close $test_file;
ok($closed, 'persistent output filehandle remains usable and closes after reader close');
is($contents, '', 'reader observes the initially empty output file');

open my $result, '<', $path or die "could not reopen output: $!";
my $result_text = do { local $/; <$result> };
close $result or die "could not close result reader: $!";
like($result_text, qr/# name fail non-local.*\@\+ = \(\);\n\z/s,
    'generated output is written after reader close');

unlink $path or die "could not remove temporary output: $!";
done_testing();
