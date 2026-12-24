use strict;
use warnings;
use Test::More;
use Carp ();

sub fail_with_carp_level {
    local $Carp::CarpLevel = 2;
    Carp::croak('boom');
}

sub render_with_eval_callback {
    my $template = '{x}';
    $template =~ s/\{(\w+)\}/fail_with_carp_level()/ge;
    return $template;
}

my $error;
eval { render_with_eval_callback() };
$error = $@;

like($error, qr/\Aboom at .* line \d+\.\n\teval \{\.\.\.\} called at .* line \d+\n\z/s,
    'CarpLevel skips the helper and reports only the eval call site');
unlike($error, qr/render_with_eval_callback\(\) called/,
    'CarpLevel does not include the substitution helper frame');

done_testing();
