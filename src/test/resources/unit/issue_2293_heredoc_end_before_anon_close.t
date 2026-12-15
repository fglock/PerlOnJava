use strict;
use warnings;
use Test::More;

sub consume { $_[0] }
my $callback = sub {
    consume(<<'END');
content
END
END
};

is($callback->(), "content\n", 'heredoc END statement is accepted before anonymous block close');

done_testing();
