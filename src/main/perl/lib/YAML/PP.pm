package YAML::PP;

#
# Original YAML::PP module by TINITA (Tina Mueller)
# A YAML 1.2 processor
#
# PerlOnJava implementation by Flavio S. Glock.
# The implementation is in: src/main/java/org/perlonjava/perlmodule/YAMLPP.java
#

use Exporter "import";
use warnings;
use strict;
use Scalar::Util qw(blessed reftype);
use XSLoader;

XSLoader::load( 'YAML::PP' );

# NOTE: The core implementation is in file:
#       src/main/java/org/perlonjava/perlmodule/YAMLPP.java

our @EXPORT_OK = qw(Load Dump LoadFile DumpFile);

my $YPP; # cache

# Detect a filehandle (GLOB, GLOB ref, IO::Handle-ish object, or CODE that does fileno).
sub _is_filehandle {
    my ($arg) = @_;
    return 0 unless defined $arg;
    return 0 unless ref $arg;
    my $rt = reftype($arg) || '';
    return 1 if $rt eq 'GLOB';
    return 1 if blessed($arg) && $arg->can('getline');
    return 0;
}

sub _slurp_fh {
    my ($fh) = @_;
    local $/;
    return scalar <$fh>;
}

sub Load {
    ($YPP ||= __PACKAGE__->new)->load_string(@_);
}

sub Dump {
    ($YPP ||= __PACKAGE__->new)->dump_string(@_);
}

# YAML::PP's object API exposes both dump() and dump_string().  The Java
# backend implements the string-producing operation directly; keep the
# standard convenience method in Perl so callers do not need to know which
# backend supplies the dumper.
sub dump {
    my ($self, @data) = @_;
    return $self->dump_string(@data);
}

sub LoadFile {
    my ($file) = @_;
    my $ypp = ($YPP ||= __PACKAGE__->new);
    if (_is_filehandle($file)) {
        return $ypp->load_string(_slurp_fh($file));
    }
    return $ypp->load_file($file);
}

sub DumpFile {
    my ($file, @data) = @_;
    my $ypp = ($YPP ||= __PACKAGE__->new);
    if (_is_filehandle($file)) {
        my $yaml = $ypp->dump_string(@data);
        print { $file } $yaml;
        return 1;
    }
    # Open file ourselves so we can produce YAML::PP-style error message
    open(my $fh, '>', $file) or die "Could not open '$file' for writing: $!\n";
    print { $fh } $ypp->dump_string(@data);
    close $fh;
    return 1;
}

# Method wrappers so $ypp->load_file($fh) / $ypp->dump_file($fh) work too,
# and so load_string in scalar context returns the first document (matches
# the CPAN YAML::PP contract).
{
    my $orig_new         = \&new;
    my $orig_load_string = \&load_string;
    my $orig_load_file   = \&load_file;
    my $orig_dump_string = \&dump_string;
    my $orig_dump_file   = \&dump_file;

    no warnings 'redefine';
    *new = sub {
        my ($class, %options) = @_;
        if ($options{parser} || $options{preserve}) {
            # Custom parsers emit YAML::PP events, and preservation needs the
            # matching constructor and emitter to retain formatting and aliases.
            require YAML::PP::PerlBackend;
            my $backend = YAML::PP::PerlBackend->new(%options);
            return bless { _perl_backend => $backend }, $class;
        }
        return $orig_new->(@_);
    };
    *load_string = sub {
        my ($self, $yaml) = @_;
        if (my $backend = $self->{_perl_backend}) {
            return $backend->load_string($yaml);
        }
        my @docs = $orig_load_string->($self, $yaml);
        return wantarray ? @docs : $docs[0];
    };
    *load_file = sub {
        my ($self, $file) = @_;
        if (my $backend = $self->{_perl_backend}) {
            return $backend->load_file($file);
        }
        if (_is_filehandle($file)) {
            return $self->load_string(_slurp_fh($file));
        }
        my @docs = $orig_load_file->($self, $file);
        return wantarray ? @docs : $docs[0];
    };
    *dump_string = sub {
        my ($self, @data) = @_;
        if (my $backend = $self->{_perl_backend}) {
            return $backend->dump_string(@data);
        }
        return $orig_dump_string->($self, @data);
    };
    *dump_file = sub {
        my ($self, $file, @data) = @_;
        if (my $backend = $self->{_perl_backend}) {
            return $backend->dump_file($file, @data);
        }
        if (_is_filehandle($file)) {
            my $yaml = $self->dump_string(@data);
            print { $file } $yaml;
            return 1;
        }
        return $orig_dump_file->($self, $file, @data);
    };
}

1;

__END__

=head1 NAME

YAML::PP - YAML 1.2 processor

=head1 SYNOPSIS

    use YAML::PP qw(Load Dump LoadFile DumpFile);

    # OO Interface
    my $ypp = YAML::PP->new(
        schema => 'Core',
        indent => 2,
        header => 1,
        cyclic_refs => 'fatal'
    );

    my $yaml = $ypp->dump_string($data);
    my $data = $ypp->load_string($yaml);

    # Functional Interface
    my $data = Load($yaml);
    my $yaml = Dump($data);

    LoadFile('file.yaml');
    DumpFile('file.yaml', $data);

=head1 DESCRIPTION

YAML::PP uses SnakeYAML to parse and emit YAML by default. When C<new> receives
a custom C<parser> or enables C<preserve>, it uses the upstream Perl loader and
dumper so parser events, styles, anchors, and aliases can be preserved.

=cut
