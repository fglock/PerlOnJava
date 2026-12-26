use strict;
use warnings;
use Test::More;

my $pod_path;
if (eval { require Pod::Find; 1 }) {
    $pod_path = Pod::Find::pod_where({ -inc => 1 }, 'perldiag');
} else {
    my ($pod_dir) = grep { $_ eq 'jar:PERL5LIB/Pod' } @INC;
    $pod_path = "$pod_dir/perldiag.pod" if defined($pod_dir) && -f "$pod_dir/perldiag.pod";
}

ok(defined($pod_path) && length($pod_path), 'core perldiag POD is discoverable');
done_testing();
