use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

BEGIN {
    $ENV{PERL_TEXT_CSV} = 0;
    require Text::CSV;
}

my ($writer, $path) = tempfile();
my $csv = Text::CSV->new({ binary => 1 }) or die Text::CSV->error_diag;
$csv->eol("\n");
ok($csv->combine('first', 'row'), 'build a CSV row');
print {$writer} $csv->string or die "write CSV row: $!";
close $writer or die "close CSV writer: $!";

my $row;
{
    open my $reader, '<', $path or die "open CSV reader: $!";
    $row = $csv->getline($reader);
    close $reader or die "close CSV reader: $!";
}
is_deeply($row, ['first', 'row'],
    'Text::CSV fallback parses through a lexical filehandle');

open my $second_reader, '<', $path or die "reopen CSV file: $!";
is_deeply($csv->getline($second_reader), ['first', 'row'],
    'a later filehandle remains usable after the fallback scope exits');
close $second_reader or die "close reopened CSV reader: $!";
unlink $path;

done_testing();
