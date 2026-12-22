use strict;
use warnings;
use Test::More tests => 2;

my $source = "template source\n";
my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, shift };
    my $source_fh;
    open $source_fh, '<', \$source or die "open warning source: $!";
    scalar <$source_fh>;
    warn 'first warning';
    warn 'second warning';
}

like($warnings[0], qr/first warning.*<\$source_fh> line 1\./s,
    'the first warning includes the active readline context');
like($warnings[1], qr/second warning.*<\$source_fh> line 1\./s,
    'later warnings in the same scope retain readline context');
