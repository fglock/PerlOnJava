use strict;
use warnings;
use Test::More;

# Class-name method calls repeated at one call site must observe method
# redefinition, @ISA changes, filehandles opened under the class name, and
# different invocant strings reaching the same site.

package Base;
sub new  { my ($class, %args) = @_; return bless {%args}, $class }
sub kind { "base" }
sub who  { "Base::who(" . $_[0] . ")" }

package Derived;
our @ISA = ('Base');
sub kind { "derived" }

package Other;
sub kind { "other" }

package FH2;
sub fileno { "class" }

package Auto;
our $AUTOLOAD;
sub AUTOLOAD { my $name = $AUTOLOAD; $name =~ s/.*:://; return if $name eq 'DESTROY'; "auto:$name" }

package main;

sub call_kind { my ($class) = @_; return $class->kind }

{
    my @seen = map { call_kind($_) } qw(Base Derived Other Derived Base);
    is_deeply(\@seen, [qw(base derived other derived base)],
        'one call site dispatches on each invocant string');
}

{
    my @seen = map { call_kind($_) } ('main::Base', '::Derived', 'Other', 'Base');
    is_deeply(\@seen, [qw(base derived other base)],
        'qualified class-name spellings resolve to the same package');
}

{
    my @objs = map { Derived->new(n => $_) } 1 .. 3;
    is(ref $objs[2], 'Derived', 'inherited constructor blesses into the invocant class');
    is($objs[2]{n}, 3, 'constructor receives its arguments');
    is(Derived->who, 'Base::who(Derived)', 'invocant string is passed as $_[0]');
}

{
    my @seen;
    for my $i (1 .. 3) {
        if ($i == 2) {
            no warnings 'redefine';
            eval 'sub Other::kind { "other2" } 1' or die $@;
        }
        push @seen, Other->kind;
    }
    is_deeply(\@seen, [qw(other other2 other2)], 'method redefinition is seen at a warm call site');
}

{
    my @seen;
    for my $i (1 .. 3) {
        if ($i == 2) {
            no warnings 'redefine';
            no strict 'refs';
            *{"Other::kind"} = sub { "other3" };
        }
        push @seen, Other->kind;
    }
    is_deeply(\@seen, [qw(other2 other3 other3)], 'glob assignment of a method is seen at a warm call site');
}

{
    my @seen;
    for my $i (1 .. 3) {
        @Derived::ISA = ('Other') if $i == 2;
        @Derived::ISA = ('Base')  if $i == 3;
        push @seen, Derived->can('new') ? 'can' : 'cannot';
    }
    is_deeply(\@seen, [qw(can cannot can)], '@ISA changes are seen at a warm call site');
}

{
    package Leaf; our @ISA = ('Base');
    package main;
    my @seen;
    for my $i (1 .. 3) {
        if ($i == 2) { no strict 'refs'; *{"Leaf::kind"} = sub { "leaf" } }
        push @seen, Leaf->kind;
    }
    is_deeply(\@seen, [qw(base leaf leaf)], 'a new override in the subclass hides the inherited method');
}

{
    my @seen;
    for my $i (1 .. 3) {
        local *Base::kind = sub { "localized" } if $i == 2;
        push @seen, Base->kind;
    }
    is_deeply(\@seen, [qw(base localized base)], 'local method override is entered and left');
}

{
    my $n = "FH2";
    my @seen;
    for my $i (1 .. 3) {
        if ($i == 2) { no strict 'refs'; open($n, '<', $0) or die "open: $!" }
        if ($i == 3) { no strict 'refs'; close($n) }
        my $r = "FH2"->fileno;
        push @seen, !defined $r ? 'undef' : $r =~ /^\d+$/ ? 'fileno' : $r;
    }
    is($seen[0], 'class', 'a class-name string calls the class method');
    is($seen[1], 'fileno', 'an open filehandle of that name takes precedence at a warm call site');
}

{
    my @seen = map { Auto->$_ } qw(foo bar);
    is_deeply(\@seen, [qw(auto:foo auto:bar)], 'AUTOLOAD sees each requested method name');
    my @again = map { Auto->foo } 1 .. 2;
    is_deeply(\@again, [qw(auto:foo auto:foo)], 'AUTOLOAD at a warm call site');
}

{
    my @seen;
    for my $m (qw(kind who kind)) { push @seen, Base->$m }
    is_deeply(\@seen, ['base', 'Base::who(Base)', 'base'], 'dynamic method names at one call site');
}

{
    package Pkg1; sub run { return Base->kind }
    package Pkg2; sub run { return Base->kind }
    package main;
    is(Pkg1::run() . Pkg2::run(), 'basebase', 'callers in different packages');
}

{
    my $err;
    for my $class ('Base', 'NoSuchClass') {
        $err = eval { $class->kind; 1 } ? '' : $@;
    }
    like($err, qr/Can't locate object method "kind" via package "NoSuchClass"/,
        'unknown class still reports the method lookup error');
}

done_testing();
