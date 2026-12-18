use strict;
use warnings;
use Test::More;
use Syntax::Keyword::Try;

my $goto_finally = 0;
try {
    goto after_try;
}
finally {
    $goto_finally++;
}

after_try:
is($goto_finally, 1, 'finally runs before goto leaves try');

my $last_finally = 0;
LOOP: {
    try {
        last LOOP;
    }
    finally {
        $last_finally++;
    }
}
is($last_finally, 1, 'finally runs before last leaves try');

my $next_finally = 0;
my $next_count = 0;
NEXT_LOOP: for (1 .. 2) {
    try {
        $next_count++;
        next NEXT_LOOP if $next_count == 1;
    }
    finally {
        $next_finally++;
    }
}
is($next_finally, 2, 'finally runs before next leaves try');

my $redo_finally = 0;
my $redo_once = 0;
REDO_LOOP: while (1) {
    try {
        if (!$redo_once++) {
            redo REDO_LOOP;
        }
        last REDO_LOOP;
    }
    finally {
        $redo_finally++;
    }
}
is($redo_finally, 2, 'finally runs before redo leaves try');

my $local_finally_goto = 0;
try {
    try { }
    finally {
        goto INNER_FINALLY;
        $local_finally_goto = 999;
      INNER_FINALLY:
        $local_finally_goto++;
    }
}
finally { }
is($local_finally_goto, 1, 'goto within nested finally remains local');

done_testing();
