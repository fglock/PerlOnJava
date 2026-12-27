use strict;
use warnings;
use Test::More;
use IPC::Open3;

my $launcher = $^X eq 'jperl' ? './jperl' : $^X;
my $child_code = <<'CHILD';
use IO::Select;
print eof(STDIN) ? "EOF\n" : "OPEN\n";
my @ready = IO::Select->new(\*STDIN)->can_read(0);
print "READY=", scalar(@ready), "\n";
CHILD

my $pid = open3(my $input, my $output, undef, $launcher, '-e', $child_code);
close $input;
my @output = <$output>;
close $output;
waitpid $pid, 0;

is($?, 0, 'child with closed standard input exits successfully');
is_deeply(\@output, ["EOF\n", "READY=1\n"],
    'unread closed standard input reports EOF and is selectable');

done_testing();
