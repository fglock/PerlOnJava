use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

my ($raw_fh, $filename) = tempfile();
binmode $raw_fh, ':raw' or die "binmode raw output: $!";
print {$raw_fh} "\x80" or die "write fixture: $!";
close $raw_fh or die "close fixture: $!";

open my $encoded_fh, '<:encoding(windows 1252)', $filename
    or die "open with Windows 1252 encoding: $!";
my $text = <$encoded_fh>;
close $encoded_fh or die "close encoded input: $!";
unlink $filename;

is($text, "\x{20ac}", 'the Windows 1252 alias decodes the euro sign');
done_testing();
