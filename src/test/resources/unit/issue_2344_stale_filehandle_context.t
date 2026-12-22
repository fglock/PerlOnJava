use strict;
use warnings;
use Test::More tests => 3;

my $source = "template source\n";

sub read_template_source {
    my ($source_fh) = @_;
    local $/;
    scalar <$source_fh>;
}

sub acquire_template_source {
    my $source_fh;
    open $source_fh, '<', \$source or die "open template source: $!";
    read_template_source($source_fh);
}

sub evaluate_template_error {
    acquire_template_source();
    eval q{ die 'template failure' };
    return $@;
}

my $error = evaluate_template_error();
like($error, qr/^template failure at \(eval \d+\) line 1\.\n\z/,
    'a later eval error does not inherit a helper readline handle');

sub read_named_template_source {
    local *SOURCE;
    open SOURCE, '<', \$source or die "open named template source: $!";
    while (defined(my $line = <SOURCE>)) {
        return $line;
    }
    return;
}

read_named_template_source();
my $named_error = eval { die 'named template failure' };
like($@, qr/^named template failure at [^,\n]+ line \d+\.\n\z/,
    'a named source handle does not leak context after its local scope ends');

my $warning;
{
    local $SIG{__WARN__} = sub { $warning = shift };
    sub read_then_warn {
        my ($source_fh) = @_;
        scalar <$source_fh>;
        warn 'read context';
    }
    my $input = "template source\n";
    open my $source_fh, '<', \$input or die "open warning source: $!";
    read_then_warn($source_fh);
}
like($warning, qr/<\$source_fh> line 1\./,
    'a warning raised during source-level reading retains filehandle context');
