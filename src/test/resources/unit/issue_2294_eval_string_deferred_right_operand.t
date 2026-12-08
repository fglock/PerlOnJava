use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::DeferredString;
    use overload
        '.'  => 'concat',
        '""' => 'force',
        fallback => 1;

    sub new {
        my ($class, $value_ref) = @_;
        return bless [$value_ref], $class;
    }

    sub concat {
        my ($self, $value, $reverse) = @_;
        my @parts = _expand($value);
        return bless [
            grep { ref($_) || length($_) }
                ($reverse ? (@parts, @$self) : (@$self, @parts))
        ], ref($self);
    }

    sub _expand {
        my ($value) = @_;
        return eval { $value->isa(__PACKAGE__) } ? @$value : "$value";
    }

    sub force {
        my ($self) = @_;
        return join '', map {
            ref($_) ? $$_
                : defined($_) ? "$_" : ''
        } @$self;
    }
}

my $left_text = 'foo';
my $right_text = 'FOO';
my $defer = Local::DeferredString->new(\$left_text);
my $other;

sub run_expression {
    my ($evaluate) = @_;
    return $evaluate->();
}

sub evaluate_deferred_expression {
    my ($source) = @_;
    return run_expression(sub { eval $source });
}

$other = Local::DeferredString->new(\$right_text);
my $combined = evaluate_deferred_expression('$defer->concat($other)');
isa_ok($combined, 'Local::DeferredString', 'eval returns a deferred concatenation');
is("$combined", 'fooFOO', 'eval keeps the deferred right operand lexical');
