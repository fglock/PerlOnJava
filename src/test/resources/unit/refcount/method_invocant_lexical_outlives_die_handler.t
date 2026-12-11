use strict;
use warnings;
use Test::More;

# A $SIG{__DIE__} handler runs before Perl unwinds the dying frames. A handler
# that drops the last outer reference to an object must therefore not destroy
# it while a dying subroutine's lexical still holds a copy: DESTROY runs only
# after that frame unwinds. Errors raised by operators (division by zero,
# strict refs) must behave like an explicit die, and a lexical that copied a
# reference argument must release it when such an error unwinds the frame.

my @log;

{
    package Counted;
    sub new { my ($class, $name) = @_; return bless { name => $name, value => 9 }, $class }
    sub DESTROY { push @log, "destroy:$_[0]{name}" }

    sub list_div { my ($self, $value) = @_; return $self->{value} / $value }
    sub shift_div { my $self = shift; my $value = shift; return $self->{value} / $value }
    sub single_div { my $self = $_[0]; return 1 / $_[1] }
    sub unused_div { my ($self, $value) = @_; return 1 / $value }
    sub temp_div { my ($self, $value) = @_; my $r = $self->{value} / $value; return $r }
    sub list_die { my ($self, $value) = @_; die "explicit\n" }
    sub shift_die { my $self = shift; die "explicit\n" }
    sub body_die {
        my ($self, $value) = @_;
        my $copy = $self->{value} + 1;
        $copy .= "x";
        die "explicit\n";
    }
    sub strict_refs {
        use strict 'refs';
        my ($self, $value) = @_;
        my $name = "not_a_ref";
        my @values = @$name;
        return 1;
    }
}

sub plain_div { my ($self, $value) = @_; return 1 / $value }
sub plain_die { my ($self, $value) = @_; die "explicit\n" }

our $global;

sub package_owner_case {
    my ($name, $call) = @_;
    @log = ();
    $global = Counted->new($name);
    {
        local $SIG{__DIE__} = sub {
            push @log, 'handler';
            undef $global;
            push @log, 'after-undef';
        };
        my $ok = eval { $call->(); 1 };
        ok(!$ok, "$name: call died");
    }
    is("@log", "handler after-undef destroy:$name",
        "$name: DESTROY waits for the dying frame's lexical");
}

package_owner_case('list_div',   sub { $global->list_div(0) });
package_owner_case('shift_div',  sub { $global->shift_div(0) });
package_owner_case('single_div', sub { $global->single_div(0) });
package_owner_case('unused_div', sub { $global->unused_div(0) });
package_owner_case('temp_div',   sub { $global->temp_div(0) });
package_owner_case('list_die',   sub { $global->list_die(0) });
package_owner_case('shift_die',  sub { $global->shift_die(0) });
package_owner_case('body_die',   sub { $global->body_die(0) });
package_owner_case('strict_refs', sub { $global->strict_refs(0) });
package_owner_case('plain_div',  sub { plain_div($global, 0) });
package_owner_case('plain_die',  sub { plain_die($global, 0) });

# Lexical outer owner.
{
    @log = ();
    my $object = Counted->new('lexical');
    {
        local $SIG{__DIE__} = sub {
            push @log, 'handler';
            undef $object;
            push @log, 'after-undef';
        };
        eval { $object->list_div(0); 1 };
    }
    is("@log", "handler after-undef destroy:lexical",
        'lexical outer owner: DESTROY waits for the dying frame');
}

# The original report: a method dividing by zero.
{
    @log = ();
    our $reported = Counted->new(9);
    {
        local $SIG{__DIE__} = sub {
            push @log, 'handler';
            undef $reported;
            push @log, 'after-undef';
        };
        eval { $reported->list_div(0); 1 };
    }
    is("@log", "handler after-undef destroy:9", 'reported case');
}

# Without any handler, an operator error must still release the reference
# copied into the dying frame's lexical.
for my $case (
    [ list_div    => sub { $_[0]->list_div(0) } ],
    [ shift_div   => sub { $_[0]->shift_div(0) } ],
    [ single_div  => sub { $_[0]->single_div(0) } ],
    [ unused_div  => sub { $_[0]->unused_div(0) } ],
    [ strict_refs => sub { $_[0]->strict_refs(0) } ],
    [ plain_div   => sub { plain_div($_[0], 0) } ],
) {
    my ($name, $call) = @$case;
    @log = ();
    my $object = Counted->new("nohandler-$name");
    my $ok = eval { $call->($object); 1 };
    ok(!$ok, "no handler, $name: call died");
    push @log, 'before-undef';
    undef $object;
    push @log, 'after-undef';
    is("@log", "before-undef destroy:nohandler-$name after-undef",
        "no handler, $name: last owner release destroys the object");
}

# The handler in effect where the error is raised decides. An outer handler
# restored by unwinding `local $SIG{__DIE__}` must not run for that error.
{
    my @seen;
    local $SIG{__DIE__} = sub { push @seen, 'outer' };
    eval { local $SIG{__DIE__}; plain_div(1, 0); 1 };
    is("@seen", '', 'operator error under a localized empty handler');
    @seen = ();
    my $code = sub { local $SIG{__DIE__}; plain_div(1, 0) };
    eval { $code->(); 1 };
    is("@seen", '', 'operator error under a handler localized in a caller');
    @seen = ();
    eval { local $SIG{__DIE__} = sub { push @seen, 'inner' }; plain_div(1, 0); 1 };
    is("@seen", 'inner', 'operator error uses the innermost handler');
    @seen = ();
    eval { plain_div(1, 0); 1 };
    is("@seen", 'outer', 'operator error invokes the handler once');
    like($@, qr/^Illegal division by zero/, '$@ holds the operator error');
}

# A handler that dies replaces the error.
{
    local $SIG{__DIE__} = sub { die "replaced\n" };
    eval { plain_div(1, 0); 1 };
    is($@, "replaced\n", 'handler die replaces an operator error');
}

done_testing();
