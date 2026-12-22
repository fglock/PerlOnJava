use strict;
use warnings;
use IPC::Open3;
use Symbol qw(gensym);
use Test::More;

my $source = <<'CHILD';
{
    package CommandLineCategory;
    use warnings::register;

    sub emit_warning {
        warnings::warnif('command line W payload');
    }
}

{
    no warnings 'CommandLineCategory';
    CommandLineCategory::emit_warning();
}
CHILD

my ($stdout, $stderr);
my $child_stderr = gensym;
my $pid = open3(undef, my $child_stdout, $child_stderr,
    $^X, '-W', '-e', $source);
{
    local $/;
    $stdout = <$child_stdout> // '';
    $stderr = <$child_stderr> // '';
}
close $child_stdout;
close $child_stderr;
waitpid($pid, 0);
is($? >> 8, 0, 'child accepts the -W command-line switch');
is($stdout, '', 'custom warning does not write to standard output');
like($stderr, qr/^command line W payload/m,
    '-W overrides lexical custom-category suppression');

done_testing;
