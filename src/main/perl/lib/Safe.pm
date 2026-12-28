package Safe;

use strict;
use warnings;

our $VERSION = '2.44_perlonjava';

BEGIN {
    local $@;
    eval { require XSLoader; XSLoader::load(__PACKAGE__); 1 };
}

# Safe.pm compatibility layer for PerlOnJava
#
# This is a minimal implementation that provides the interface used by CPAN.pm.
# CPAN.pm uses Safe->reval() to evaluate trusted CPAN metadata (package indexes,
# CHECKSUMS files). Since this metadata comes from CPAN mirrors and is trusted,
# we use regular eval instead of actual sandboxing.
#
# Note: opcode masks use conservative source-level checks rather than Perl's
# internal optree sandbox. Do not use this for evaluating untrusted code.

my $root_counter = 0;

my %restricted_op = map { $_ => 1 } qw(
    accept bind chdir chmod chown connect exec fcntl fork ioctl kill
    link listen lstat mkdir open readlink rename rmdir shutdown socket
    stat symlink sysopen system truncate unlink
);

# Establish a default operation mask while keeping explicit mask calls able to
# add operations that are not in the conservative built-in scan list.
my %default_denied_op = (%restricted_op, exit => 1);

sub new {
    my ($class, $namespace) = @_;
    $namespace //= "Safe::Root" . $root_counter++;
    bless {
        namespace => $namespace,
        permit    => {},
        deny      => { %default_denied_op },
        mask_mode => 'deny',
    }, $class;
}

my %browse_op = map { $_ => 1 } qw(lstat readlink stat);

# Recognize the complete source before treating a denied word as data.
# Anything outside this literal subset keeps the conservative source scan.
my $data_space = qr/[ \t\r\n\f]+|\#[^\n]*/;
my $data_token = qr{
      '(?:[^'\\]|\\[^\n])*'
    | "(?:[^"\\\$\@]|\\[\\\"\$\@nrtfae])*"
    | -?[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?
    | => | [,+] | ([\[\]{}()])
}x;
my %data_closing = ('[' => ']', '{' => '}', '(' => ')');

sub _is_literal_data {
    my ($source) = @_;
    pos($source) = 0;

    # An empty-delimited single-quoted heredoc is literal through the next
    # empty line. Here its constant left operand prevents evaluation.
    if ($source =~ /\A0&&<<'';[ \t]*(?:\#[^\n]*)?\n/gc) {
        return unless $source =~ /\G(?:[^\n]+\n)*+\n/gc;
    }

    1 while $source =~ /\G$data_space/gc;
    $source =~ /\G\$[A-Za-z_][A-Za-z_0-9]*[ \t]*=/gc;

    my @closers;
    while ($source =~ /\G(?:$data_space|$data_token)/gc) {
        next unless defined $1;
        if (exists $data_closing{$1}) {
            push @closers, $data_closing{$1};
        } else {
            return unless @closers && pop(@closers) eq $1;
        }
    }
    return if @closers;

    my $ended_statement = $source =~ /\G;/gc;
    1 while $source =~ /\G$data_space/gc;
    return 1 if pos($source) == length($source);

    # Only a marker at the beginning of a physical line after the complete
    # statement can make the rest of the source non-executable.
    return $ended_statement && $source =~ /\G(?<=\n)__END__(?=\n|\z)/gc;
}

sub _masked_operation {
    my ($self, $code) = @_;
    my $mode = $self->{mask_mode} // 'none';
    return if $mode eq 'none';

    # Preserve the conservative source mask. When a lexical check establishes
    # literal and comment boundaries, ignore those spans for this scan only.
    # Include explicitly named operations even when they are not built in here.
    my %ops_to_scan = %restricted_op;
    $ops_to_scan{$_} = 1 for keys %{$self->{deny} // {}};
    $ops_to_scan{$_} = 1 for keys %{$self->{permit} // {}};
    my $verified;
    for my $op (keys %ops_to_scan) {
        next unless $code =~ /\b\Q$op\E\b/;
        if ($mode eq 'deny') {
            next unless $self->{deny}{$op};
        } else {
            next if $self->{permit}{$op};
            next if $self->{permit}{':browse'} && $browse_op{$op};
        }
        unless ($verified) {
            $verified = 1;
            return if _is_literal_data($code);
            $code = _mask_scan_source($code) if defined &_mask_scan_source;
        }
        return $op if $code =~ /\b\Q$op\E\b/;
    }
    return;
}

sub _install_shared_subs {
    my ($self) = @_;
    my $namespace = $self->{namespace};
    return unless $namespace =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;

    no strict 'refs';
    for my $source_package (keys %{$self->{shared_subs} // {}}) {
        next unless $source_package =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;
        for my $name (keys %{$self->{shared_subs}{$source_package}}) {
            my $code = *{"${source_package}::${name}"}{CODE};
            *{"${namespace}::${name}"} = $code if $code;
        }
    }
}

sub _install_shared_vars {
    my ($self) = @_;
    my $namespace = $self->{namespace};
    return unless $namespace =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;

    no strict 'refs';
    for my $source_package (keys %{$self->{shared_vars} // {}}) {
        next unless $source_package =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;
        for my $requested_name (keys %{$self->{shared_vars}{$source_package}}) {
            my ($sigil, $name) = $requested_name =~ /\A([\$\@%])([A-Za-z_]\w*)\z/;
            next unless defined $sigil;
            my $source = "${source_package}::${name}";
            my $target = "${namespace}::${name}";
            *{$target} = $sigil eq '$' ? \${$source}
                : $sigil eq '@' ? \@{$source}
                : \%{$source};
        }
    }
}

sub reval {
    my ($self, $code, $strict) = @_;

    if (my $op = $self->_masked_operation($code)) {
        $@ = "'$op' trapped by operation mask";
        return undef;
    }
    
    # For PerlOnJava, we trust CPAN metadata - no sandboxing needed
    # The $strict parameter is ignored (would enable 'use strict' in real Safe)
    
    # Install only explicitly shared subs into the compartment stash, then
    # evaluate there so strict subs resolves those names without exposing the
    # rest of the caller's package.
    _install_shared_vars($self);
    _install_shared_subs($self);
    my $eval_package = $self->{namespace};
    $eval_package = 'Safe'
        unless $eval_package =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;
    my $wrapped = qq{package $eval_package; no strict 'vars'; $code};
    
    # Simple eval - just return the result
    my $result = eval $wrapped;
    
    # If there was an error, return undef (caller can check $@)
    return $@ ? undef : $result;
}

# Evaluate and return list context
sub reval_list {
    my ($self, $code, $strict) = @_;
    
    my @result;
    my $ok = eval {
        @result = eval $code;
        1;
    };
    
    if (!$ok || $@) {
        return ();
    }
    
    return @result;
}

sub erase {
    my ($self) = @_;
    my $namespace = $self->{namespace};
    return 1 unless $namespace =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;

    no strict 'refs';
    %{"${namespace}::"} = ();
    return 1;
}

# Compile code (returns code ref)
sub rdo {
    my ($self, $file) = @_;
    return do $file;
}

# Permission methods
sub permit {
    my ($self, @ops) = @_;
    $self->{mask_mode} = 'permit';
    $self->{permit}{$_} = 1 for @ops;
    return $self;
}

sub permit_only {
    my ($self, @ops) = @_;
    $self->{mask_mode} = 'permit';
    $self->{permit} = {};
    $self->{permit}{$_} = 1 for @ops;
    return $self;
}

sub deny {
    my ($self, @ops) = @_;
    $self->{mask_mode} = 'deny' if $self->{mask_mode} eq 'none';
    $self->{deny}{$_} = 1 for @ops;
    return $self;
}

sub deny_only {
    my ($self, @ops) = @_;
    $self->{mask_mode} = 'deny';
    $self->{deny} = {};
    $self->{deny}{$_} = 1 for @ops;
    return $self;
}

# Mask methods - stubs
sub mask {
    my $self = shift;
    if (@_) {
        $self->{mask} = shift;
        return $self;
    }
    return $self->{mask} // '';
}

# Share variables with compartment - stub
sub share {
    my ($self, @vars) = @_;
    my $source_package = caller;
    for my $requested_name (@vars) {
        my $name = $requested_name;
        if (my ($sigil, $varname) = $name =~ /\A([\$\@%])([A-Za-z_]\w*)\z/) {
            $self->{shared_vars}{$source_package}{"$sigil$varname"} = 1;
        } else {
            $name =~ s/\A&//;
            next unless $name =~ /\A[A-Za-z_]\w*\z/;
            $self->{shared_subs}{$source_package}{$name} = 1;
        }
    }
    push @{$self->{share} //= []}, @vars;
    return $self;
}

sub share_from {
    my ($self, $pkg, $vars) = @_;
    for my $requested_name (@$vars) {
        my $name = $requested_name;
        if (my ($sigil, $varname) = $name =~ /\A([\$\@%])([A-Za-z_]\w*)\z/) {
            $self->{shared_vars}{$pkg}{"$sigil$varname"} = 1;
        } else {
            $name =~ s/\A&//;
            next unless $name =~ /\A[A-Za-z_]\w*\z/;
            $self->{shared_subs}{$pkg}{$name} = 1;
        }
    }
    push @{$self->{share_from}{$pkg} //= []}, @$vars;
    return $self;
}

# Get/set the namespace root
sub root {
    my $self = shift;
    if (@_) {
        $self->{namespace} = shift;
    }
    return $self->{namespace};
}

# Access a variable in the compartment (stub - just returns the glob)
sub varglob {
    my ($self, $varname) = @_;
    my $ns = $self->{namespace};
    no strict 'refs';
    return *{"${ns}::${varname}"};
}

# Wrap a code ref to run in compartment (stub - returns unwrapped)
sub wrap_code_ref {
    my ($self, $code) = @_;
    return $code;
}

# Wrap code refs in a data structure (stub - returns unchanged)
sub wrap_code_refs_within {
    my ($self, $data) = @_;
    return $data;
}

1;

__END__

=head1 NAME

Safe - PerlOnJava stub for Safe compartments

=head1 SYNOPSIS

    use Safe;
    
    my $compartment = Safe->new();
    my $result = $compartment->reval('1 + 1');  # Returns 2

=head1 DESCRIPTION

This is a compatibility implementation of Safe.pm for PerlOnJava. It provides
the interface used by CPAN.pm to evaluate trusted CPAN metadata and enforces a
conservative source-level subset of opcode masks.

B<WARNING>: This is not an optree sandbox. Do not use this module to evaluate
untrusted code.

=head1 METHODS

=over 4

=item new($namespace)

Create a new Safe object. The optional $namespace is stored but not used
for actual compartmentalization.

=item reval($code)

Evaluate $code using regular eval and return the result.

=item permit(@ops), permit_only(@ops), deny(@ops), deny_only(@ops)

Apply conservative checks for security-sensitive filesystem, process, and
socket operations. Tag and explicit-op support is intentionally incomplete.

=item root()

Get/set the namespace name.

=item share(@vars), share_from($package, \@vars)

Accept variable sharing specifications but do not enforce them.

=back

=head1 LIMITATIONS

This stub does not provide:

=over 4

=item * Optree-level code sandboxing

=item * Complete Opcode tag and operation coverage

=item * Namespace isolation

=back

=head1 SEE ALSO

L<CPAN> - The module that uses this stub

=head1 COPYRIGHT

This is a PerlOnJava compatibility stub.

=cut
