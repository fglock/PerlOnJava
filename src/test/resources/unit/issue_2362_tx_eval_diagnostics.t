use strict;
use warnings;
use Test::More tests => 3;

my $template_error;
{
    no strict;
    eval q{
        package Local::TXEvalStrictSubs;
        use strict;
        include 'template';
    };
    $template_error = $@;
}
like($template_error, qr/syntax error\b.+?\binclude\b/s,
    'strict subs rejects an unimported indirect include call in string eval');

my $input = "template source\n";
sub read_with_localized_handle {
    local *TX_TEMPLATE_SOURCE;
    open TX_TEMPLATE_SOURCE, '<', \$input or die "open: $!";
    local $/;
    scalar <TX_TEMPLATE_SOURCE>;
}
read_with_localized_handle();
my $die_error = eval { die 'template failure' };
like($@, qr/^template failure at [^,\n]+ line \d+\.\n\z/,
    'a localized template input handle does not leak into a later die');

my $source = "template source\n";
sub read_template_source {
    my ($fh) = @_;
    local $/;
    scalar <$fh>;
}
sub acquire_template_source {
    my $fh;
    open $fh, '<', \$source or die "open: $!";
    read_template_source($fh);
}
sub evaluate_template_error {
    acquire_template_source();
    eval q{ die 'template failure' };
    return $@;
}
my $eval_error = evaluate_template_error();
like($eval_error, qr/^template failure at \(eval \d+\) line 1\.\n\z/,
    'a helper readline does not leak into a later string eval error');
