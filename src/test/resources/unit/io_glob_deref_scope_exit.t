use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

{
    no strict 'refs';
    my $io_ref = *STDOUT{IO};
    my $glob = *$io_ref;
    ok(defined $glob, 'anon glob from *STDOUT{IO} is defined');
    is("$glob", '*__ANON__::__ANONIO__', 'anon glob from *STDOUT{IO} stringifies as *__ANON__::__ANONIO__');
}

ok(defined fileno(STDOUT), 'STDOUT still has a fileno after *$io_ref block exit');
ok(print(STDOUT ""), 'STDOUT is still writable after *$io_ref block exit');

{
    my $io_ref = *STDOUT{IO};
    my %h = (g => *$io_ref);
    ok(defined $h{g}, 'hash-stored glob from *STDOUT{IO} is defined');
}

ok(defined fileno(STDOUT), 'STDOUT still has a fileno after hash-stored *$io_ref block exit');
ok(print(STDOUT ""), 'STDOUT is still writable after hash-stored *$io_ref block exit');

{
    my ($tfh, $path) = tempfile(UNLINK => 1);
    close $tfh;

    open(TEST_NAMED_FH, '>', $path) or die "open named: $!";
    {
        no strict 'refs';
        my $io_ref = *TEST_NAMED_FH{IO};
        my $glob = *$io_ref;
        ok(defined $glob, 'anon glob from *TEST_NAMED_FH{IO} is defined');
    }
    ok(defined fileno(TEST_NAMED_FH), 'named handle still has fileno after *$io_ref block exit');
    ok(print(TEST_NAMED_FH "named\n"), 'named handle still writable after *$io_ref block exit');
    ok(close(TEST_NAMED_FH), 'named handle closes cleanly');

    open(my $lex_fh, '>', $path) or die "open lexical: $!";
    {
        no strict 'refs';
        my $io_ref = *{$lex_fh}{IO};
        my $glob = *$io_ref;
        ok(defined $glob, 'anon glob from lexical *{$fh}{IO} is defined');
    }
    ok(defined fileno($lex_fh), 'lexical handle still has fileno after *$io_ref block exit');
    ok(print($lex_fh "lexical\n"), 'lexical handle still writable after *$io_ref block exit');
    ok(close($lex_fh), 'lexical handle closes cleanly');
}

done_testing();
