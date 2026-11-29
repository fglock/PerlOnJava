package Issue2199::CallerImporter;

our $INTO;

sub import {
    my $class = shift;
    my $global_opts = {};
    $global_opts->{into} = caller;
    $INTO = $global_opts->{into};
}

1;
