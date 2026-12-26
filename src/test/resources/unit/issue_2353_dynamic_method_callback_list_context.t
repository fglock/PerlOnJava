use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::DynamicMethod;
    our $AUTOLOAD;

    sub new { bless { methods => $_[1] }, $_[0] }

    sub AUTOLOAD {
        my $self = $_[0];
        (my $name = $AUTOLOAD) =~ s/.*:://;
        my $method = $self->{methods}{$name}
            or die "Unknown method $name";
        goto &$method;
    }

    sub DESTROY { }
}

package main;

my ($before_want, $after_want);
my $before_cb = sub { $before_want = wantarray; return qw/ignored values/ };
my $after_cb = sub { $after_want = wantarray; return qw/ignored values/ };
my $method = sub { return ($_[0], $_[1]) };

my $before_wrapper = sub {
    my $self = shift;
    if (wantarray) {
        () = $self->$before_cb(@_);
        return $self->$method(@_);
    }
    return scalar $self->$method(@_);
};

my $after_wrapper = sub {
    my $self = shift;
    if (wantarray) {
        my @result = $self->$method(@_);
        () = $self->$after_cb(@_);
        return @result;
    }
    return scalar $self->$method(@_);
};

my $before = Local::DynamicMethod->new({ doit => $before_wrapper });
my $after = Local::DynamicMethod->new({ doit => $after_wrapper });

my @before_result = $before->doit('before');
my @after_result = $after->doit('after');

ok($before_want, 'before callback sees list context through dynamic method dispatch');
ok($after_want, 'after callback sees list context through dynamic method dispatch');
