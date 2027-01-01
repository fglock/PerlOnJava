use strict;
use warnings;
use Test::More;

plan skip_all => 'clean %ENV nested $^X check is Unix-only' if $^O eq 'MSWin32';

sub run_child_env {
    open my $fh, '-|', $^X, '-le', 'print "$_=$ENV{$_}" for sort keys %ENV'
        or die "open failed: $!";
    local $/;
    my $out = <$fh>;
    close $fh;
    return ($?, $out);
}

{
    local %ENV = (FOO => 'bar');
    my ($status, $out) = run_child_env();
    is($status, 0, 'nested $^X exits 0 with cleared %ENV');
    is($out, "FOO=bar\n",
        'nested $^X with cleared %ENV does not inherit or inject extra env vars');
}

{
    local %ENV = (
        FOO => 'bar',
        __CF_USER_TEXT_ENCODING => '0x1F5:0x0:0x0',
    );
    my ($status, $out) = run_child_env();
    is($status, 0, 'nested $^X exits 0 when __CF_USER_TEXT_ENCODING is explicitly set');
    is($out, "FOO=bar\n__CF_USER_TEXT_ENCODING=0x1F5:0x0:0x0\n",
        'nested $^X preserves __CF_USER_TEXT_ENCODING when explicitly set in %ENV');
}

done_testing();
