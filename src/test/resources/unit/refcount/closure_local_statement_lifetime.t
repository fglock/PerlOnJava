use strict;
use warnings;
use Test::More tests => 7;

our $marker = 'outer';
our @events;
{
    package ClosureLocalStatementLifetime;
    sub DESTROY { push @main::events, $main::marker }
}
sub make_reader {
    my $value = bless {}, 'ClosureLocalStatementLifetime';
    return sub { $value };
}
sub check_event {
    my ($expected, $description) = @_;
    is_deeply(\@events, [$expected], $description);
    @events = ();
}

{ local $marker = 'inner'; my $reader = make_reader(); $reader->(); }
check_event('inner', 'void call releases before restoring local');
{ local $marker = 'inner'; my $reader = make_reader(); scalar $reader->(); }
check_event('outer', 'last scalar result survives restoration');
{ local $marker = 'inner'; my $reader = make_reader(); scalar $reader->(); 1; }
check_event('inner', 'later statement clears scalar result before scope exit');
{ local $marker = 'inner'; my $reader = make_reader(); }
check_event('outer', 'last returned closure survives restoration');
{ local $marker = 'inner'; my $reader = make_reader(); 1; }
check_event('inner', 'later statement clears returned closure before scope exit');
{ my $reader; local $marker = 'inner'; $reader = make_reader(); $reader->(); }
check_event('outer', 'lexical declared before local releases after restoration');
{ local $marker = 'inner'; my $reader = make_reader(); $reader->(); 1; }
check_event('inner', 'later statement preserves void call lifetime');
