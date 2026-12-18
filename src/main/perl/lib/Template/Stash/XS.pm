package Template::Stash::XS;

# PerlOnJava: XS Stash is not available. Fall back to the pure Perl
# Template::Stash which provides identical functionality.
#
# Template::Stash before 3.106 does $root->{$item} on an array root when
# DEFAULT checks an existing value, so older releases get a corrected _assign.
# Later releases carry the corrected and hardened _assign themselves, and an
# override would shadow it.

use strict;
use warnings;
use Template::Stash;
use Scalar::Util qw(blessed);

our @ISA = ('Template::Stash');

if (eval { $Template::Stash::VERSION < 3.106 }) {
    no warnings 'redefine';
    *_assign = sub {
        my ($self, $root, $item, $args, $value, $default) = @_;
        my $rootref = ref $root;
        my $atroot  = ($root eq $self);
        $args    ||= [];
        $default ||= 0;

        return undef unless $root and defined $item;
        return undef if $Template::Stash::PRIVATE && $item =~ /$Template::Stash::PRIVATE/;

        if ($rootref eq 'HASH' || $atroot) {
            return ($root->{ $item } = $value)
                unless $default && $root->{ $item };
        }
        elsif ($rootref eq 'ARRAY' && $item =~ /^-?\d+$/) {
            return ($root->[$item] = $value)
                unless $default && $root->[$item];
        }
        elsif (blessed($root)) {
            return $root->$item(@$args, $value)
                unless $default && $root->$item();
        }
        else {
            die "don't know how to assign to [$root].[$item]\n";
        }

        return undef;
    };
}

1;
