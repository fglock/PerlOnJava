use strict;
use warnings;
use Test::More;

{
    package Issue2472::Node;

    sub children {
        my ($self) = @_;
        push @{$self->{contexts}}, defined(wantarray) && !wantarray ? 'scalar' : 'other';
        return $self->{children};
    }
}

my $node = bless { children => [qw(first second third)], contexts => [] },
    'Issue2472::Node';
my @removed = splice $node->children->@*, 0, 1, 'replacement';
is_deeply(\@removed, ['first'], 'splice returns the removed element');
is_deeply($node->{children}, [qw(replacement second third)],
    'splice mutates the array returned by the method');
is_deeply($node->{contexts}, ['scalar'], 'the method runs once in scalar context');

my @named = (1, 2);
is(splice(@named, 0, 1), 1, 'splice still accepts a named array');

done_testing;
