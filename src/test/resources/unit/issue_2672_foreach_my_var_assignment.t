use strict;
use warnings;
use feature 'state';
use Test::More;

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };

    my ($got_topic, $got_var);
    for (my $tmp = "hello") {
        $got_topic = $_;
        $got_var = $tmp;
        $_ = "mutated";
    }
    is($got_topic, "hello", 'for (my $tmp = expr) sets $_');
    is($got_var, "hello", 'for (my $tmp = expr) sets $tmp');
    is_deeply(\@warnings, [], 'no warnings emitted for for (my $tmp = expr)');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };

    our $our_tmp;
    my ($got_topic, $got_var);
    for (our $our_tmp2 = "our_val") {
        $got_topic = $_;
        $got_var = $our_tmp2;
    }
    is($got_topic, "our_val", 'for (our $var = expr) sets $_');
    is($got_var, "our_val", 'for (our $var = expr) sets $var');
    is_deeply(\@warnings, [], 'no warnings emitted for for (our $var = expr)');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };

    my ($got_topic, $got_var);
    for (state $state_tmp = "state_val") {
        $got_topic = $_;
        $got_var = $state_tmp;
    }
    is($got_topic, "state_val", 'for (state $var = expr) sets $_');
    is($got_var, "state_val", 'for (state $var = expr) sets $var');
    is_deeply(\@warnings, [], 'no warnings emitted for for (state $var = expr)');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    eval "use diagnostics; 1" or die $@;
    is_deeply(\@warnings, [], 'use diagnostics emits no warnings');
}

done_testing();
