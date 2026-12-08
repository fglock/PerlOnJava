use strict;
use warnings;
use Test::More tests => 2;

{
    package Issue2295::Object;
    our @CLASS_MEMBERS = qw(member);
}

{
    package Issue2295::ClassMemberHash;
    sub import {
        my $package = caller;
        my $getset = sub : lvalue {
            my $object = shift;
            my $name = shift;
            $name = $package . '::' . $name;
            $object->{$name} = shift if @_;
            $object->{$name};
        };
        for my $name (@_) {
            no strict 'refs';
            *{$package . '::' . $name} = sub : lvalue {
                my $object = shift;
                &{$getset}($object, $name, @_);
            };
        }
    }
}
{ package Issue2295::Object; Issue2295::ClassMemberHash->import('member'); }

sub capture_stdout (&) {
    unshift @_, 1, 0, 0, 0;
    goto &_capture_tee;
}

sub _capture_tee {
    my ($stdout, $stderr, $merge, $tee, $callback) = @_;
    return $callback->();
}

my $object = bless {}, 'Issue2295::Object';
capture_stdout { $object->member = 'written through captured callback' };
is($object->{'Issue2295::Object::member'}, 'written through captured callback',
    'generated hash lvalue accessor remains assignable inside a goto callback');

my $undefined_slot = bless {}, 'Issue2295::Object';
my $ok = eval { capture_stdout { $undefined_slot->member = 'initialized' }; 1 };
ok($ok && $undefined_slot->{'Issue2295::Object::member'} eq 'initialized',
    'an initially undef hash slot remains a writable lvalue in callback context');
