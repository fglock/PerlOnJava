package syntax;

use strict;
use warnings;

our $VERSION = '0.01';

sub _parse_feature_name {
    my ($feature) = @_;
    my @parts = split m{/}, $feature;
    my @camel = map {
        join '', map { ucfirst($_) } split /_/, $_
    } @parts;
    my $pkg  = join '::', 'Syntax', 'Feature', @camel;
    my $file = join('/', 'Syntax', 'Feature', @camel) . '.pm';
    return ($pkg, $file);
}

sub _mkopt {
    my ($args) = @_;
    my @opts;
    my $i = 0;
    while ($i < @$args) {
        my $name = $args->[$i++];
        next unless defined $name;
        my $opt;
        if ($i < @$args && (!defined($args->[$i]) || ref($args->[$i]))) {
            $opt = $args->[$i++];
        }
        push @opts, [ $name, $opt ];
    }
    return \@opts;
}

sub import {
    my ($class, @args) = @_;
    my $target = caller;
    return $class->import_into($target, @args);
}

sub unimport {
    my ($class, @args) = @_;
    my $target = caller;
    return $class->unimport_from($target, @args);
}

sub import_into {
    my ($class, $target, @args) = @_;
    my $opts = _mkopt(\@args);
    for my $item (@$opts) {
        my ($feature, $options) = @$item;
        my ($pkg, $file) = _parse_feature_name($feature);
        require $file;
        if (my $install = $pkg->can('install')) {
            $pkg->$install(
                into       => $target,
                options    => $options,
                identifier => $feature,
                outer      => \@args,
            );
        }
    }
    return;
}

sub unimport_from {
    my ($class, $target, @args) = @_;
    my $opts = _mkopt(\@args);
    for my $item (@$opts) {
        my ($feature, $options) = @$item;
        my ($pkg, $file) = _parse_feature_name($feature);
        require $file;
        if (my $uninstall = $pkg->can('uninstall')) {
            $pkg->$uninstall(
                from       => $target,
                identifier => $feature,
                outer      => \@args,
            );
        } elsif ($feature ne 'method') {
            require Carp;
            Carp::carp("Feature '$feature' ($pkg) does not implement uninstall");
        }
    }
    return;
}

1;

__END__

=head1 NAME

syntax - PerlOnJava compatibility dispatcher for parser features

=head1 DESCRIPTION

Dispatches C<use syntax ...> and C<no syntax ...> to C<Syntax::Feature::*>
modules using C<install> / C<uninstall>, while supporting PerlOnJava's
built-in C<method> syntax extension.

=cut
