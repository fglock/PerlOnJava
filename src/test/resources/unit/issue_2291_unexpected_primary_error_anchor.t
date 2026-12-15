use strict;
use warnings;
use Test::More;
use IPC::Open3 qw(open3);
use Symbol qw(gensym);

my $launcher = $^X eq 'jperl' ? './jperl' : $^X;
my $stderr = gensym;
my $pid = open3(undef, my $stdout, $stderr, $launcher, '-e', '+{ ;; };');
my $output = do { local $/; <$stdout> } . do { local $/; <$stderr> };
waitpid $pid, 0;

ok($? != 0, 'malformed primary expression fails to compile');
like($output, qr/near ";;\s*"/, 'syntax excerpt starts at the consumed unexpected token');

done_testing();
