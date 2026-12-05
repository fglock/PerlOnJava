use strict;
use warnings;
use Test::More;

{
    package DefinedContext::Cursor;

    sub next {
        $main::cursor_next_context =
            !defined wantarray ? 'VOID' : wantarray ? 'LIST' : 'SCALAR';
        return (1, 2);
    }

    package DefinedContext::ResultSet;

    sub cursor { return bless {}, 'DefinedContext::Cursor' }
}

my $resultset = bless {}, 'DefinedContext::ResultSet';
our $cursor_next_context;

ok(defined $resultset->cursor->next, 'defined accepts a cursor row');
is($cursor_next_context, 'SCALAR', 'defined calls the method in scalar context');

done_testing();
