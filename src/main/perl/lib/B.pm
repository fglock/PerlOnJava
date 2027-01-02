package B;

#      B.pm
#
#      Original Copyright (c) 1996, 1997, 1998 Malcolm Beattie
#
#      You may distribute under the terms of either the GNU General Public
#      License or the Artistic License, as specified in the README file.
#
#      This is a minimal stub implementation for PerlOnJava.
#      PerlOnJava implementation by Flavio S. Glock.
#
# Minimal B module for PerlOnJava
# Provides basic functionality for Test2

use strict;
use warnings;

our $VERSION = '1.88';

# Export functionality
use Exporter 'import';
our @EXPORT_OK = qw(svref_2object class perlstring safename walksymtable ppname OPf_KIDS
    main_cv main_root main_start CVf_ANON CVf_CONST SVf_IOK SVf_NOK SVf_POK
    SVf_IVisUV SVp_IOK SVp_NOK SVp_POK);
our %EXPORT_TAGS = (
    all => \@EXPORT_OK,
);

# Flag indicating this is a stub implementation with limited introspection
our $INCOMPLETE = 1;

use constant OPf_KIDS => 4;

# SV flags - using standard Perl 5 values
use constant {
    SVf_IOK => 0x00000100,
    SVf_NOK => 0x00000200,
    SVf_POK => 0x00000400,
    SVf_IVisUV => 0x80000000,
    SVp_IOK => 0x00001000,
    SVp_NOK => 0x00002000,
    SVp_POK => 0x00004000,
};

# CV flags
use constant {
    CVf_METHOD    => 0x0001,
    CVf_CONST     => 0x0004,
    CVf_ISXSUB    => 0x0008,
    CVf_ANON      => 0x0080,
    CVf_UNIQUE    => 0x0100,
};

# Stub classes for B objects
package B::SV {
    sub new {
        # Native B objects keep an SV pointer without owning the referent.
        # Store the runtime's equivalent non-owning view so the target remains
        # inspectable during DESTROY without extending its Perl lifetime.
        my $self = bless {}, $_[0];
        Internals::jperl_b_object_store_reference($self, $_[1]);
        return $self;
    }

    sub REFCNT {
        # The $self->{ref} slot is a non-owning runtime view. Ask the runtime
        # for the Perl-visible count while accounting for the active B frame.
        Internals::SvREFCNT($_[0]->{ref}, 1);
    }

    sub object_2svref {
        require Scalar::Util;
        return $_[0]->{ref}
            if Scalar::Util::reftype($_[0]) eq 'HASH';

        require Internals;
        return Internals::jperl_b_object_2svref(${$_[0]});
    }

    sub RV {
        my $self = shift;
        my $r = $self->{ref};
        if (ref($r) eq 'SCALAR' || ref($r) eq 'REF') {
            return B::svref_2object($$r);
        }
        # For other reference types, return the referent wrapped
        return B::SV->new($r);
    }

    sub FLAGS {
        my $self = shift;
        my $r = $self->{ref};

        if (ref($r) eq 'SCALAR') {
            my $v = $$r;
            return 0 unless defined $v;
            require Internals;
            my $flags = Internals::jperl_b_scalar_flags($v);
            if (!ref($v) && $v =~ /\A[0-9]+\z/) {
                my $digits = $v;
                $digits =~ s/\A0+(?=\d)//;
                my $signed_max = '9223372036854775807';
                my $unsigned_max = '18446744073709551615';
                my $above_signed = length($digits) > length($signed_max)
                    || (length($digits) == length($signed_max)
                        && $digits gt $signed_max);
                my $within_unsigned = length($digits) < length($unsigned_max)
                    || (length($digits) == length($unsigned_max)
                        && $digits le $unsigned_max);
                $flags |= B::SVf_IVisUV() if $above_signed && $within_unsigned;
            }
            return $flags;
        }

        return 0;
    }
}

package B::PVIV {
    our @ISA = ('B::SV');
}

package B::CV {
    our @ISA = ('B::SV');
    use overload '${}' => sub {
        require Scalar::Util;
        my $identity = Scalar::Util::refaddr($_[0]->{ref}) // 0;
        return \$identity;
    }, fallback => 1;

    # Introspect code reference to extract package and sub name
    sub _introspect {
        my $self = shift;
        return if $self->{_introspected};
        $self->{_introspected} = 1;
        $self->{_sub_name} = '__ANON__';
        $self->{_pkg_name} = 'main';
        $self->{_is_anon}  = 1;
        $self->{_pkg_anonymous} = 0;
        require Scalar::Util;
        if ($self->{ref} && (Scalar::Util::reftype($self->{ref}) // '') eq 'CODE') {
            eval { require Sub::Util };
            return if $@;  # Sub::Util not available, use defaults
            my $fqn = Sub::Util::subname($self->{ref});
            if (defined $fqn && $fqn ne '__ANON__') {
                # Phase D-W2c: PerlOnJava's set_subname comes from
                # Sub::Util (not Sub::Name). Also consult
                # Sub::Util::_is_renamed for the same flag.
                no strict 'refs';
                my $renamed = 0;
                if (exists $Sub::Name::{_is_renamed}) {
                    $renamed = Sub::Name::_is_renamed($self->{ref}) ? 1 : 0;
                }
                if (!$renamed && exists $Sub::Util::{_is_renamed}) {
                    $renamed = Sub::Util::_is_renamed($self->{ref}) ? 1 : 0;
                }
                # Split "Package::Name::subname" into package and name.
                # Allow empty subname (set_subname("") returns "").
                if ($fqn =~ /^(.+)::([^:]*)$/) {
                    my ($pkg, $name) = ($1, $2);
                    # Verify the sub still exists in the stash. Stubs whose
                    # stash entry has been deleted/cleared/undefined should be
                    # treated as anonymous (matching Perl 5's GV anonymization).
                    # Exception: CVs explicitly renamed via Sub::Name::subname
                    # (or Sub::Util::set_subname) carry a private flag; in
                    # real Perl their CvGV points to a free-floating GV with
                    # the assigned name, and NAME should always reflect that.
                    my $slot_matches = 0;
                    if (!$renamed) {
                        no strict 'refs';
                        my $slot = *{$fqn}{CODE};
                        if (defined $slot) {
                            local $@;
                            $slot_matches = eval {
                                require Scalar::Util;
                                Scalar::Util::refaddr($slot) == Scalar::Util::refaddr($self->{ref});
                            } ? 1 : 0;
                        }
                    }
                    if ($renamed || $slot_matches) {
                        $self->{_pkg_name} = $pkg;
                        $self->{_sub_name} = $name;
                        $self->{_is_anon}  = ($name eq '__ANON__') ? 1 : 0;
                    } else {
                        # Stash entry gone — extract package for STASH but
                        # keep NAME as __ANON__ and CVf_ANON set
                        $self->{_pkg_name} = $pkg;
                    }
                } elsif ($renamed) {
                    # Bare rename like set_subname("foo", $code) — empty
                    # package, set name explicitly.
                    $self->{_sub_name} = $fqn;
                    $self->{_is_anon}  = 0;
                }
            }
            if (eval { require Internals; Internals::jperl_is_anonymous_stash($self->{_pkg_name}) }) {
                $self->{_pkg_name} = '__ANON__';
                $self->{_pkg_anonymous} = 1;
            }
            my $forward_pkg = eval { Internals::jperl_cv_forward_reference_package($self->{ref}) };
            # Once the compile-time stash has been anonymized, its former
            # package name is no longer a valid CvSTASH.  Forward-reference
            # metadata must not restore that detached package name.
            if (defined $forward_pkg && length $forward_pkg && !$self->{_pkg_anonymous}) {
                $self->{_gv_package} = $self->{_pkg_name};
                $self->{_pkg_name} = $forward_pkg;
            }
        }
    }

    sub GV {
        my $self = shift;
        $self->_introspect;
        return B::GV->new($self->{_sub_name}, $self->{_gv_package} // $self->{_pkg_name}, $self->{ref});
    }
    
    sub STASH {
        my $self = shift;
        $self->_introspect;
        return B::SPECIAL->new(0) if $self->{_pkg_anonymous};
        return B::STASH->new($self->{_pkg_name});
    }
    
    sub FILE {
        my $self = shift;
        return "-e" unless $self->{ref} && ref($self->{ref}) eq 'CODE';
        local $@;
        return "-e" unless eval { require Internals; 1 };
        my ($file) = Internals::jperl_cv_start_location($self->{ref});
        return defined($file) && length($file) ? $file : "-e";
    }
    
    sub START {
        # Return a B::COP (control op) so optree walkers find file/line info.
        # Real Perl returns the first op of the sub body; for PerlOnJava use
        # Internals::jperl_cv_start_location when available.
        my $self = shift;
        my $ref = $self->{ref};
        if ($ref && ref($ref) eq 'CODE') {
            local $@;
            eval { require Internals; 1 } or return B::NULL->new();
            my @loc = Internals::jperl_cv_start_location($ref);
            if (@loc >= 2) {
                my ($file, $line) = @loc;
                $file ||= "-e";
                $line ||= 0;
                # Interpreted bodies can lack line metadata; only unresolved
                # forward references should have a null START op.
                my $forward_pkg = Internals::jperl_cv_forward_reference_package($ref);
                return B::NULL->new()
                    if defined($forward_pkg) && length($forward_pkg);
                $self->_introspect;
                my $identity = Internals::jperl_cv_start_identity($ref);
                my $start = B::COP->new($file, $line, $self->{_pkg_name}, $identity);
                my @end_loc = Internals->can('jperl_cv_end_location')
                    ? Internals::jperl_cv_end_location($ref) : ();
                if (@end_loc >= 2 && $end_loc[1] > $line) {
                    $start->set_next(B::COP->new(
                        $end_loc[0] || $file, $end_loc[1], $self->{_pkg_name}));
                }
                return $start;
            }
        }
        return B::NULL->new();
    }
    
    sub ROOT {
        my ($self) = @_;
        my $tree = $self->_optree;
        return B::OP->_at($tree, 1) if $tree;
        my $code = $self->{ref};
        return B::NULL->new() unless defined($code) && defined(&$code);
        return B::OP->new();
    }

    sub _optree {
        my ($self) = @_;
        return $self->{optree} if $self->{optree};
        return unless defined $self->{ref};
        my $rows = Internals::jperl_cv_optree($self->{ref}) or return;
        require PadWalker;
        my @names = PadWalker::_ordered_pad_names(PadWalker::peek_sub($self->{ref}));
        my %slots = map { $names[$_] => $_ } 1 .. $#names;
        $self->_introspect;
        for my $index (1 .. $#$rows) {
            my $row = $rows->[$index];
            my ($name, $lexical) = @$row;
            if ($name eq 'variable') {
                my $sigil = substr($lexical, 0, 1);
                my $slot = $slots{$lexical};
                $row->[0] = defined($slot)
                    ? $sigil eq '$' ? 'padsv' : $sigil eq '@' ? 'padav' : 'padhv'
                    : $sigil eq '$' ? 'gvsv' : $sigil eq '@' ? 'rv2av' : 'rv2hv';
                $row->[1] = $slot // 0;
            }
            for (my $child = $row->[3]; $child; $child = $rows->[$child][4]) {
                $rows->[$child][9] = $index;
            }
        }
        return $self->{optree} = [$rows, $self->{_pkg_name}];
    }

    sub PADLIST {
        my ($self) = @_;
        return B::NULL->new() unless defined($self->{ref}) && ref($self->START) ne 'B::NULL';
        require PadWalker;
        my $pad = PadWalker::peek_sub($self->{ref});
        my @names = PadWalker::_ordered_pad_names($pad);
        my @cells = (B::SPECIAL->new(0), map { B::svref_2object($pad->{$_}) } @names[1 .. $#names]);
        for my $template (Internals::jperl_cv_anonymous_pad($self->{ref})) {
            push @names, '&';
            push @cells, B::CV->new($template);
        }
        return B::PADLIST->new(B::PADNAMELIST->new(\@names), B::AV->_from_pad(\@cells));
    }

    sub const_sv {
        # Return a scalar ref to 0 so ${$cv->const_sv} is false
        return \0;
    }

    sub SV {
        my $self = shift;
        return B::SV->new($self->{ref});
    }
    
    sub CvFLAGS {
        my $self = shift;
        $self->_introspect;
        my $flags = $self->{_is_anon} ? B::CVf_ANON() : 0;
        local $@;
        if (eval { require Internals; Internals::jperl_cv_is_constant($self->{ref}) }) {
            $flags |= B::CVf_CONST();
        }
        return $flags;
    }

    sub XSUB {
        my $self = shift;
        my $ref = $self->{ref};
        if ($ref && ref($ref) eq 'CODE') {
            local $@;
            if (eval { require Scalar::Util; require Class::XSAccessor; 1 }) {
                my $address = Scalar::Util::refaddr($ref);
                return 1 if $Class::XSAccessor::_is_emulated_xsub{$address};
            }
        }
        # Other PerlOnJava code is Java bytecode or interpreted Perl, not XS.
        return 0;
    }
}

package B::GV {
    our @ISA = ('B::SV');
    
    sub new {
        my ($class, $name, $pkg, $code) = @_;
        return bless { name => $name, package => $pkg, code => $code }, $class;
    }
    
    sub NAME {
        my $self = shift;
        return $self->{name};
    }
    
    sub SAFENAME { B::safename($_[0]->NAME) }

    sub STASH {
        my $self = shift;
        return B::STASH->new($self->{package});
    }

    sub _cv {
        my $self = shift;
        return B::CV->new($self->{code})
            if defined $self->{code} && ref($self->{code}) eq 'CODE';

        my $cv = $self->CV();
        return ref($cv) eq 'B::CV' ? $cv : undef;
    }

    sub FILE {
        my $self = shift;
        my $cv = $self->_cv();
        return $cv ? $cv->FILE() : '-e';
    }

    sub LINE {
        my $self = shift;
        my $cv = $self->_cv();
        return 0 unless $cv;

        my $start = $cv->START();
        return ref($start) eq 'B::COP' ? $start->line() : 0;
    }

    sub SV {
        my $self = shift;
        my $glob = $self->{ref};
        if (defined $glob) {
            local $@;
            my $sv_val = eval { ${*{$glob}} };
            if (!$@ && defined $sv_val) {
                return B::SV->new(\${*{$glob}});
            }
        }
        return B::SPECIAL->new(0);  # 0 = index for 'Nullsv'
    }

    sub IO {
        my $self = shift;
        my $name = $self->{name};
        my $pkg  = $self->{package};
        my $glob = $self->{ref};
        if (!defined $glob && defined $name && defined $pkg) {
            no strict 'refs';
            $glob = \*{"${pkg}::${name}"};
        }
        return B::IO->new($glob, $name, $pkg);
    }

    sub FORM {
        my $self = shift;
        my $format = Internals::jperl_b_format_at($self->{package} . '::' . $self->{name});
        return defined $format ? B::FM->new($format) : B::SPECIAL->new(0);
    }

    # GvFLAGS returns the GV flag bits. PerlOnJava does not track real GV
    # flags, but we can approximate GVf_IMPORTED_CV by comparing the CV's
    # original package (recorded via Sub::Util introspection) against this
    # GV's stash. When a sub is imported into another package via typeglob
    # assignment (Exporter style), the CV remembers its home package, so
    # if they disagree we report the IMPORTED_CV bit. This is what callers
    # such as Pod::Coverage rely on to skip imported helpers.
    sub GvFLAGS {
        my $self = shift;
        my $name = $self->{name};
        my $pkg  = $self->{package};
        return 0 unless defined $name && defined $pkg && length $name;
        my $fqn = "${pkg}::${name}";
        # PerlOnJava records typeglob CODE assignments (Exporter imports
        # like `*Dst::name = \&Src::name`) in an internal map. Expose that
        # as the GVf_IMPORTED_CV bit so callers like Pod::Coverage skip
        # imported helpers without forcing every package to document them.
        if (Internals::jperl_is_imported_sub($fqn)) {
            return B::GVf_IMPORTED_CV();
        }
        # Constants defined via `use constant` are stored in PerlOnJava as
        # CODE slots with an empty prototype. Real Perl uses proxy constant
        # subroutines (PCS) and tags them with GVf_IMPORTED_CV so Pod
        # coverage tools skip them; mirror that here so packages that only
        # declare constants don't fail Pod::Coverage tests.
        no strict 'refs';
        my $code = *{$fqn}{CODE};
        if (defined $code) {
            my $proto = prototype($code);
            if (defined $proto && $proto eq '') {
                return B::GVf_IMPORTED_CV();
            }
        }
        return 0;
    }

    # CV slot accessor: return a B::CV for the sub installed under this glob,
    # or B::SPECIAL/Nullsv when the slot is empty. Pod::Coverage and friends
    # call this to inspect the underlying coderef.
    sub CV {
        my $self = shift;
        my $name = $self->{name};
        my $pkg  = $self->{package};
        my $fqn  = $pkg . '::' . $name;
        no strict 'refs';
        my $code = *{$fqn}{CODE};
        if (defined $code) {
            return B::CV->new($code);
        }
        return B::SPECIAL->new(0);
    }
}

package B::FM {
    our @ISA = ('B::CV');

    sub new { B::SV::new(@_) }

    sub GV {
        my $name = Internals::jperl_b_format_name($_[0]->{ref});
        return B::SPECIAL->new(0) unless defined $name;
        my ($package, $leaf) = $name =~ /\A(.*)::([^:]*)\z/;
        return B::GV->new($leaf // $name, $package // 'main');
    }
}

package B::IO {
    sub new {
        my ($class, $glob, $name, $pkg) = @_;
        return bless { glob => $glob, name => $name, package => $pkg }, $class;
    }

    sub IoFLAGS {
        my $self = shift;
        # File::Slurp uses the UNTAINT flag (0x10) to recognize DATA handles.
        # PerlOnJava does not expose full IO flag state, but identifying DATA
        # preserves the behavior that matters to its __DATA__ reader path.
        return (defined $self->{name} && $self->{name} eq 'DATA') ? 16 : 0;
    }
}

package B::SPECIAL {
    sub new {
        my ($class, $index) = @_;
        return bless \$index, $class;
    }
}

package B::AV {
    our @ISA = ('B::SV');

    sub new {
        my ($class, $ref) = @_;
        return bless { ref => $ref }, $class;
    }

    sub _from_pad {
        my ($class, $cells) = @_;
        return bless { cells => $cells }, $class;
    }

    sub MAX {
        my ($self) = @_;
        return $self->{cells} ? $#{ $self->{cells} } : $#{ $self->{ref} };
    }

    sub ARRAYelt {
        my ($self, $index) = @_;
        return B::SPECIAL->new(0) if $index < 0 || $index > $self->MAX;
        return $self->{cells} ? $self->{cells}[$index]
            : B::svref_2object(\$self->{ref}[$index]);
    }

    sub ARRAY {
        my ($self) = @_;
        my @cells = map { $self->ARRAYelt($_) } 0 .. $self->MAX;
        return wantarray ? @cells : $cells[-1];
    }
}

package B::PADLIST {
    sub new { bless [$_[1], $_[2]], $_[0] }
    sub MAX { 1 }
    sub ARRAYelt { $_[0][$_[1]] // B::SPECIAL->new(0) }
    sub ARRAY { return wantarray ? @{ $_[0] } : $_[0][1] }
}

package B::PADNAMELIST {
    sub new { bless $_[1], $_[0] }
    sub MAX { $#{ $_[0] } }
    sub ARRAYelt {
        my ($self, $index) = @_;
        return B::SPECIAL->new(0) if $index < 0 || $index > $self->MAX;
        return B::PADNAME->new($self->[$index]);
    }
    sub ARRAY {
        my ($self) = @_;
        my @names = map { B::PADNAME->new($_) } @$self;
        return wantarray ? @names : $names[-1];
    }
}

package B::PADNAME {
    sub new { bless [$_[1]], $_[0] }
    sub PV { $_[0][0] }
    sub PVX { $_[0][0] }
}

package B::STASH {
    sub new {
        my ($class, $pkg) = @_;
        return bless { package => $pkg }, $class;
    }
    
    sub NAME {
        my $self = shift;
        return $self->{package};
    }
}

package B::OP {
    use overload '${}' => sub { \$_[0]->{identity} }, fallback => 1;

    sub new {
        my $class = shift;
        return bless { line => 1, next => undef, identity => B::_next_op_identity() }, $class;
    }

    sub _at {
        my ($class, $tree, $index) = @_;
        return B::NULL->new() unless $tree && $index;
        my $row = $tree->[0][$index];
        $class = $row->[0] eq 'nextstate' ? 'B::COP'
            : $row->[0] =~ /\A(?:cond_expr|and|or|dor)\z/ ? 'B::LOGOP'
            : $row->[3] ? 'B::UNOP' : 'B::OP';
        return bless { tree => $tree, row => $row, identity => $row->[8],
            file => $row->[6], line => $row->[7], stash => $tree->[1] }, $class;
    }

    sub name { $_[0]->{row} ? $_[0]->{row}[0] : 'null' }
    sub targ { $_[0]->{row} ? ($_[0]->{row}[1] // 0) : 0 }
    sub flags { $_[0]->{row} && $_[0]->{row}[3] ? B::OPf_KIDS() : 0 }
    sub private { $_[0]->{row} ? $_[0]->{row}[2] : 0 }
    sub type {
        require B::OpNames;
        return $B::OpNames::TYPES{$_[0]->name};
    }
    sub sibling { $_[0]->_link(4) }
    sub parent { $_[0]->_link(9) }
    sub _link {
        my ($self, $column) = @_;
        return B::NULL->new() unless $self->{row};
        return B::OP->_at($self->{tree}, $self->{row}[$column]);
    }
    
    sub line {
        my $self = shift;
        return $self->{line};
    }
    
    sub next {
        my $self = shift;
        return $self->{row} ? $self->_link(5) : ($self->{next} || B::NULL->new());
    }

    sub set_next {
        my ($self, $next) = @_;
        $self->{next} = $next;
        return $self;
    }
}

package B::UNOP {
    our @ISA = ('B::OP');
    sub first { $_[0]->_link(3) }
}

package B::LOGOP {
    our @ISA = ('B::UNOP');
    sub other { $_[0]->_link(10) }
}

package B::NULL {
    sub new {
        my $class = shift;
        my $null = 0;
        return bless \$null, $class;
    }

    sub next {
        return undef;
    }
}

package B::COP {
    # COP = "control op" -- carries file and line number metadata.
    # In real Perl, COP nodes are scattered through the optree at statement
    # boundaries. In PerlOnJava we synthesize one per CV with the best
    # location info available.
    our @ISA = ('B::OP');

    sub new {
        my ($class, $file, $line, $stash, $identity) = @_;
        return bless {
            file => $file // "-e",
            line => $line // 0,
            stash => $stash // 'main',
            next => undef,
            identity => $identity // B::_next_op_identity(),
        }, $class;
    }

    sub file {
        my $self = shift;
        return $self->{file};
    }

    sub stashpv {
        my $self = shift;
        return $self->{stash};
    }

    sub next {
        my $self = shift;
        return $self->SUPER::next();
    }
}

package B;

my $op_identity = 0;
sub _next_op_identity { --$op_identity }

sub ppname {
    my $number = int($_[0]);
    require B::OpNames;
    return if $number < 0 || $number > $#B::OpNames::NAMES;
    return 'pp_' . $B::OpNames::NAMES[$number];
}

sub main_cv {
    my $code = Internals::jperl_main_cv();
    return defined($code) ? B::CV->new($code) : B::NULL->new();
}

sub main_root {
    my $cv = main_cv();
    return $cv->isa('B::CV') ? $cv->ROOT : B::NULL->new();
}

sub main_start {
    my $cv = main_cv();
    return B::NULL->new() unless $cv->isa('B::CV');
    my $tree = $cv->_optree;
    return $tree ? B::OP->_at($tree, abs($tree->[0][0])) : B::NULL->new();
}

sub walksymtable {
    my ($stash, $method, $recurse, $prefix) = @_;
    $prefix = '' unless defined $prefix;
    no strict 'refs';
    for my $symbol (sort keys %$stash) {
        my $qualified = 'main::' . $prefix . $symbol;
        if ($symbol =~ /::\z/) {
            my $package = $prefix . $symbol;
            next if svref_2object(\*{$package})->NAME eq 'main::' || $package eq '<none>::';
            walksymtable(\%{$qualified}, $method, $recurse, $package) if $recurse->($package);
        }
        else {
            svref_2object(\*{$qualified})->$method();
        }
    }
}

# Utility: extract B:: class name from a B object
sub class {
    my $obj = shift;
    my $name = ref $obj;
    $name =~ s/^B:://;
    return $name;
}

# Main introspection function
sub svref_2object {
    # IMPORTANT: Do NOT do `my $ref = shift` — that creates a local variable
    # holding a reference, which inflates the referent's selective refcount
    # by 1 (via setLargeRefCounted). Use $_[0] (an alias into @_) instead,
    # which doesn't increment refcount. This is critical for DBIC's
    # refcount() function which calls B::svref_2object($_[0])->REFCNT
    # and expects the refcount to not be inflated by the call chain.
    my $type = ref($_[0]);

    # A plain CODE scalar (e.g. from \&f in interpreter mode) has ref() eq 'CODE'.
    # A CODE-typed scalar passed directly (not wrapped in REFERENCE) also needs
    # to be treated as a CV — detect it via Scalar::Util::reftype as well.
    if ($type eq 'CODE') {
        return B::CV->new($_[0]);
    }

    # Scalar::Util::reftype sees through blessing; use it as a fallback
    # for cases where ref() returns a package name (blessed code ref).
    require Scalar::Util;
    my $rtype = Scalar::Util::reftype($_[0]) // '';
    if ($rtype eq 'CODE') {
        return B::CV->new($_[0]);
    }

    if ($rtype eq 'FORMAT') {
        return B::FM->new($_[0]);
    }

    if ($rtype eq 'GLOB') {
        my ($name, $pkg) = Internals::jperl_b_gv_metadata($_[0]);
        my $gv = B::GV->new($name // '', $pkg // 'main');
        Internals::jperl_b_object_store_reference($gv, $_[0]);
        return $gv;
    }

    if ($type eq 'SCALAR') {
        return B::PVIV->new($_[0]);
    }

    return B::SV->new($_[0]);
}

sub end_av {
    require Internals;
    return B::AV->new(Internals::jperl_end_av_ref());
}

# GV flag for "this CV was imported". Real Perl uses 0x80 in older perls and
# 0x4000 in newer ones; Pod::Coverage falls back to 0x80 when this is missing.
# Returning 0 here means GvFLAGS() & GVf_IMPORTED_CV() is always 0 (PerlOnJava
# doesn't track this), which is what callers default to anyway.
sub GVf_IMPORTED_CV() { return 0x80; }

# Convert a string to its Perl source representation
# This is used by modules like Specio for code generation
sub perlstring {
    my ($str) = @_;
    return 'undef' unless defined $str;
    
    # Escape special characters
    $str =~ s/\\/\\\\/g;
    $str =~ s/"/\\"/g;
    $str =~ s/\$/\\\$/g;    # Escape $ to prevent interpolation
    $str =~ s/\@/\\\@/g;    # Escape @ to prevent interpolation
    $str =~ s/\n/\\n/g;
    $str =~ s/\r/\\r/g;
    $str =~ s/\t/\\t/g;
    $str =~ s/\f/\\f/g;
    $str =~ s/\a/\\a/g;
    $str =~ s/\e/\\e/g;
    # Escape non-printable characters
    $str =~ s/([\x00-\x1f\x7f-\xff])/sprintf("\\x%02x", ord($1))/ge;
    # Keep generated Perl source byte-safe, matching core B::perlstring.
    $str =~ s/([\x{100}-\x{10ffff}])/sprintf("\\x{%x}", ord($1))/ge;
    
    return qq{"$str"};
}

sub safename {
    my ($name) = @_;
    $name =~ s/^\c?/^?/
        or $name =~ s/^([\cA-\cZ\c\\c[\c]\c_\c^])/"^" . chr(utf8::unicode_to_native(64 ^ ord($1)))/e;
    return $name;
}

# Return the quoted string value used by B for regexps and other scalars.
sub cstring {
    require XString;
    return XString::cstring($_[0]);
}

# Special SV names
our @specialsv_name = ('Nullsv', '&PL_sv_undef', '&PL_sv_yes', '&PL_sv_no');

1;

__END__

=head1 NAME

B - Minimal stub implementation for PerlOnJava

=head1 SYNOPSIS

    use B;
    my $cv = B::svref_2object(\&some_sub);
    print $cv->GV->NAME;

=head1 DESCRIPTION

This is an incomplete stub implementation of the B module for PerlOnJava.
It provides minimal functionality for Test2::Util::Sub but cannot provide
accurate introspection of code references.

The module sets C<$B::INCOMPLETE = 1> to indicate it should not be used 
for tests requiring full B functionality.

However, the classes and functions are still available for code (like Test2)
that can work with limited B functionality.

=head1 LIMITATIONS

- CV flags are generic (only CVf_ANON is set for anonymous subs)
- File locations are not tracked
- Anonymous subs report package as 'main' and name as '__ANON__'

=head1 AUTHOR

Original B module by Malcolm Beattie, C<mbeattie@sable.ox.ac.uk>

PerlOnJava implementation by Flavio S. Glock.

=head1 COPYRIGHT

Original Copyright (c) 1996, 1997, 1998 Malcolm Beattie

You may distribute under the terms of either the GNU General Public
License or the Artistic License, as specified in the README file.

=cut

# Note: In a complete Perl implementation, this module would return false (0;)
# to make tests skip B-dependent functionality, but PerlOnJava's require doesn't
# check return values yet. The module is intentionally incomplete.
1;
