use strict;
use warnings;
use Test::More;
use IPC::Open3 qw(open3);
use Symbol qw(gensym);

sub syntax_error_output {
    my ($launcher, @arguments) = @_;
    my $stderr = gensym;
    my $pid = open3(undef, my $stdout, $stderr, $launcher, @arguments);
    my $output = do { local $/; <$stdout> } . do { local $/; <$stderr> };
    waitpid $pid, 0;
    return ($?, $output);
}

my @launchers = $^X =~ m{(?:^|/)jperl(?:-exec)?\z}
    ? (
        { program => './jperl', prefix => [], label => 'JVM' },
        { program => './jperl', prefix => [ '--interpreter' ], label => 'interpreter' },
    )
    : ({ program => $^X, prefix => [], label => 'standard Perl' });

for my $launcher (@launchers) {
    my ($exit, $output) = syntax_error_output(
        $launcher->{program}, @{$launcher->{prefix}}, '-e', '+{ ;; };');
    ok($exit != 0, "$launcher->{label} rejects a malformed primary expression");
    like($output, qr/near ";;\s*"/,
        "$launcher->{label} anchors the syntax excerpt at the consumed token");

    ($exit, $output) = syntax_error_output(
        $launcher->{program}, @{$launcher->{prefix}}, '-e', '+{ ; return }');
    ok($exit != 0, "$launcher->{label} rejects the PLP-style malformed expression");
    like($output, qr/near ";\s*return\s*"/,
        "$launcher->{label} preserves the PLP diagnostic near semicolon and return");
}

done_testing();
