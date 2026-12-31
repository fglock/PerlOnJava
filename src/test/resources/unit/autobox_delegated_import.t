use strict;
use warnings;
use Test::More;

{
    package LocalBoxMethods;
    sub fetch { $_[0]->{$_[1]} }
    our $AUTOLOAD;
    sub AUTOLOAD {
        (my $name = $AUTOLOAD) =~ s/.*:://;
        return $_[0]->{$name};
    }

    package LocalBoxPragma;
    BEGIN { $INC{'LocalBoxPragma.pm'} = __FILE__ }
    sub import {
        require autobox;
        autobox::import($_[0], HASH => 'LocalBoxMethods');
    }
    sub unimport { autobox::unimport($_[0], 'HASH') }
}

my $value = { key => 'bound' };
{
    use LocalBoxPragma;
    my $declared = eval { $value->fetch('key') };
    is($declared, 'bound', 'a delegated import binds hash methods in the importing scope') or diag($@);
    my $dynamic = eval { { key => 'autoloaded' }->key };
    is($dynamic, 'autoloaded', 'a delegated binding can dispatch AUTOLOAD on a hash literal') or diag($@);
    {
        no LocalBoxPragma;
        my $disabled = eval { $value->fetch('key') };
        ok(!defined($disabled) && $@ =~ /unblessed reference/,
            'a delegated unimport removes the binding in its own scope');
    }
    my $restored = eval { $value->fetch('key') };
    is($restored, 'bound', 'the outer delegated binding resumes after unimport') or diag($@);
}
my $outside = eval { $value->fetch('key') };
ok(!defined($outside) && $@ =~ /unblessed reference/,
    'the delegated binding ends at the original lexical boundary');

our $debug_calls;
BEGIN { $debug_calls = 0 }
{
    use autobox HASH => 'LocalBoxMethods', DEBUG => sub { ++$debug_calls };
    my $direct = eval { $value->fetch('key') };
    is($direct, 'bound', 'direct autobox imports still install bindings') or diag($@);
    is($debug_calls, 1, 'direct autobox import invokes DEBUG exactly once');
}
{
    BEGIN { autobox->import(HASH => 'LocalBoxMethods') }
    my $begun = eval { $value->fetch('key') };
    is($begun, 'bound', 'an explicit BEGIN import also reaches its source scope') or diag($@);
}

done_testing;
