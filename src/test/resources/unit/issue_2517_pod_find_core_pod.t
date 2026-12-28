use strict;
use warnings;
use Test::More;
use Config ();

SKIP: {
    skip 'bundled core POD discovery is PerlOnJava-specific', 1
        unless $Config::Config{archname} =~ /^java-/;

my $pod_path;
if (eval { require Pod::Find; 1 }) {
    $pod_path = Pod::Find::pod_where({ -inc => 1 }, 'perldiag');
}
if (!defined $pod_path) {
    for my $pod_dir (@INC) {
        my $candidate = "$pod_dir/perldiag.pod";
        if (-f $candidate) {
            $pod_path = $candidate;
            last;
        }
    }
}

ok(defined($pod_path) && length($pod_path), 'core perldiag POD is discoverable');
}
done_testing();
