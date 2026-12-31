package Bit::Vector;

use strict;
use warnings;
use Math::BigInt;

# Bit::Vector::Overload reopens this package under strict 'vars'.
use vars qw(@CONFIG);

our $VERSION = '7.4';

my $NEXT_ID = 0;
my %STATE;

sub _new_vec {
    my ($class, $bits, $value, $set_bits) = @_;
    $class = ref($class) || $class;
    my $id = ++$NEXT_ID;
    $STATE{$id} = {
        bits     => 0 + $bits,
        value    => $value // Math::BigInt->new(0),
        set_bits => $set_bits // {},
    };
    return bless \$id, $class;
}

sub _state {
    my ($self) = @_;
    die "Bit::Vector: not a Bit::Vector object\n"
        unless ref($self) && defined($$self) && exists $STATE{$$self};
    return $STATE{$$self};
}

sub DESTROY {
    my ($self) = @_;
    delete $STATE{$$self} if ref($self) && defined($$self);
}

sub Version   { '7.4' }
sub Word_Bits { 64 }
sub Long_Bits { 64 }

sub new { shift->Create(@_) }

sub Create {
    my ($class, $bits, $count) = @_;
    _check_size($bits);
    $count = 1 unless defined $count;

    my @vectors = map { _new_vec($class, $bits) } 1 .. $count;

    return wantarray ? @vectors : $vectors[-1];
}

sub Shadow {
    my ($self) = @_;
    my $s = _state($self);
    return _new_vec($self, $s->{bits});
}

sub Clone {
    my ($self) = @_;
    my $s = _state($self);
    return _new_vec($self, $s->{bits}, $s->{value}->copy, { %{ $s->{set_bits} } });
}

sub Copy {
    my ($self, $other) = @_;
    my $s1 = _state($self);
    my $s2 = _state($other);
    die "Bit::Vector::Copy(): set size mismatch\n" unless $s1->{bits} == $s2->{bits};
    $s1->{value} = $s2->{value}->copy;
    $s1->{set_bits} = { %{ $s2->{set_bits} } };
    return;
}

sub Resize {
    my ($self, $bits) = @_;
    _check_size($bits);
    my $s = _state($self);
    $bits = 0 + $bits;
    if ($bits < $s->{bits}) {
        for my $k (keys %{ $s->{set_bits} }) {
            delete $s->{set_bits}{$k} if $k >= $bits;
        }
    }
    $s->{bits} = $bits;
    _sync_value_from_bits($self);
    return;
}

sub new_Dec {
    my ($class, $bits, $value) = @_;
    my $self = $class->Create($bits);
    $self->from_Dec($value);
    return $self;
}

sub new_Bin {
    my ($class, $bits, $string) = @_;
    my $self = $class->Create($bits);
    $self->from_Bin($string);
    return $self;
}

sub Size { _state($_[0])->{bits} }

sub from_Dec {
    my ($self, $value) = @_;
    my $s = _state($self);
    die "Bit::Vector::from_Dec(): not a decimal number\n"
        unless defined($value) && "$value" =~ /\A[+-]?\d+\z/;

    my $modulus = Math::BigInt->new(2)->bpow($s->{bits});
    my $number = Math::BigInt->new("$value")->bmod($modulus);
    $number->badd($modulus) if $number->is_neg;
    $s->{value} = $number;
    _set_bits_from_value($self);
    return $self;
}

sub to_Dec {
    my ($self) = @_;
    my $s = _state($self);
    return '0' unless $s->{bits};

    _sync_value_from_bits($self);
    my $number = $s->{value}->copy;
    my $sign = Math::BigInt->new(2)->bpow($s->{bits} - 1);
    if ($number->bcmp($sign) >= 0) {
        $number->bsub($sign->copy->bmul(2));
    }
    return "$number";
}

sub from_Bin {
    my ($self, $string) = @_;
    my $s = _state($self);
    die "Bit::Vector::from_Bin(): input string syntax error\n"
        unless defined($string) && "$string" =~ /\A[01]*\z/;

    $s->{set_bits} = {};
    my $len = length("$string");
    my $n = $len < $s->{bits} ? $len : $s->{bits};
    for my $i (0 .. $n - 1) {
        $s->{set_bits}{$i} = 1 if substr("$string", $len - 1 - $i, 1) eq '1';
    }
    _sync_value_from_bits($self);
    return;
}

sub to_Bin {
    my ($self) = @_;
    my $s = _state($self);
    return '' unless $s->{bits};
    return join '', map { $s->{set_bits}{$_} ? '1' : '0' } reverse 0 .. $s->{bits} - 1;
}

sub Concat {
    my ($self, $other) = @_;
    return $self->Concat_List($other);
}

sub Concat_List {
    my ($self, @others) = @_;
    my $class = ref($self) || $self;
    my $s = _state($self);
    my $bits = $s->{bits};
    _sync_value_from_bits($self);
    my $value = $s->{value}->copy;
    my %set_bits = %{ $s->{set_bits} };

    for my $other (@others) {
        die "Bit::Vector::Concat_List(): not a Bit::Vector object\n"
            unless ref($other) && $other->isa('Bit::Vector');
        my $os = _state($other);
        _sync_value_from_bits($other);
        $value->blsft($os->{bits})->badd($os->{value});
        %set_bits = map { $_ + $os->{bits} => 1 } keys %set_bits;
        $set_bits{$_} = 1 for keys %{ $os->{set_bits} };
        $bits += $os->{bits};
    }

    return _new_vec($class, $bits, $value, \%set_bits);
}

sub Chunk_Store {
    my ($self, $chunk_bits, $offset, $value) = @_;
    my $s = _state($self);
    _check_size($chunk_bits);
    die "Bit::Vector::Chunk_Store(): chunk size out of range\n"
        unless $chunk_bits > 0 && $chunk_bits <= Long_Bits();
    die "Bit::Vector::Chunk_Store(): offset out of range\n"
        unless defined($offset) && "$offset" =~ /\A\d+\z/
            && $offset < $s->{bits};
    die "Bit::Vector::Chunk_Store(): not an integer\n"
        unless defined($value) && "$value" =~ /\A[+-]?\d+\z/;

    my $decimal = "$value";
    my $negative = $decimal =~ s/\A-//;
    $decimal =~ s/\A\+//;
    $decimal =~ s/\A0+(?=\d)//;
    my @bits;
    while ($decimal ne '0') {
        my ($quotient, $carry) = ('', 0);
        for my $digit (split //, $decimal) {
            my $number = $carry * 10 + $digit;
            my $next = int($number / 2);
            $quotient .= $next if length($quotient) || $next;
            $carry = $number % 2;
        }
        push @bits, $carry;
        $decimal = length($quotient) ? $quotient : '0';
    }
    @bits = (0) unless @bits;
    @bits = @bits[0 .. $chunk_bits - 1]
        if @bits > $chunk_bits;
    push @bits, (0) x ($chunk_bits - @bits);
    if ($negative) {
        my $found_one = 0;
        for my $bit (@bits) {
            if ($found_one) {
                $bit = $bit ? 0 : 1;
            } elsif ($bit) {
                $found_one = 1;
            }
        }
    }
    my $stored_bits = $chunk_bits;
    $stored_bits = $s->{bits} - $offset if $offset + $stored_bits > $s->{bits};

    for my $index (0 .. $stored_bits - 1) {
        my $target = $offset + $index;
        !$bits[$index]
            ? delete $s->{set_bits}{$target}
            : ($s->{set_bits}{$target} = 1);
    }
    _sync_value_from_bits($self);
    return;
}

sub Chunk_Read {
    my ($self, $chunk_bits, $offset) = @_;
    my $s = _state($self);
    _check_size($chunk_bits);
    die "Bit::Vector::Chunk_Read(): offset out of range\n"
        unless defined($offset) && $offset =~ /\A\d+\z/
            && $offset + $chunk_bits <= $s->{bits};

    my @chunk = map { $s->{set_bits}{$_} ? 1 : 0 }
        $offset .. $offset + $chunk_bits - 1;
    if ($chunk_bits == 64 && $chunk[-1]) {
        my $found_one = 0;
        for my $bit (@chunk) {
            if ($found_one) {
                $bit = $bit ? 0 : 1;
            } elsif ($bit) {
                $found_one = 1;
            }
        }
    }

    my @digits = (0);
    for my $bit (reverse @chunk) {
        my $carry = $bit;
        for my $digit (0 .. $#digits) {
            my $value = $digits[$digit] * 2 + $carry;
            $digits[$digit] = $value % 10;
            $carry = int($value / 10);
        }
        while ($carry) {
            push @digits, $carry % 10;
            $carry = int($carry / 10);
        }
    }
    my $result = join '', reverse @digits;
    return "-$result" if $chunk_bits == 64 && $s->{set_bits}{$offset + 63};
    return $result;
}

sub Bit_Off {
    my ($self, $index) = @_;
    $index = _check_index('Bit_Off', $self, $index);
    delete _state($self)->{set_bits}{$index};
    return;
}

sub Bit_On {
    my ($self, $index) = @_;
    $index = _check_index('Bit_On', $self, $index);
    _state($self)->{set_bits}{$index} = 1;
    return;
}

sub Empty {
    _state($_[0])->{set_bits} = {};
    return;
}

sub Fill {
    my ($self) = @_;
    my $s = _state($self);
    $s->{set_bits} = { map { $_ => 1 } 0 .. $s->{bits} - 1 };
    return;
}

sub Interval_Empty {
    my ($self, $lower, $upper) = @_;
    $lower = _check_index('Interval_Empty', $self, $lower);
    $upper = _check_index('Interval_Empty', $self, $upper);
    die "Bit::Vector::Interval_Empty(): minimum > maximum index\n"
        if $lower > $upper;
    my $s = _state($self);
    delete $s->{set_bits}{$_} for $lower .. $upper;
    return;
}

sub Interval_Fill {
    my ($self, $lower, $upper) = @_;
    $lower = _check_index('Interval_Fill', $self, $lower);
    $upper = _check_index('Interval_Fill', $self, $upper);
    die "Bit::Vector::Interval_Fill(): minimum greater than maximum\n"
        if $lower > $upper;
    my $s = _state($self);
    $s->{set_bits}{$_} = 1 for $lower .. $upper;
    return;
}

sub AndNot {
    my ($self, $left, $right) = @_;
    my $s  = _state($self);
    my $sl = _state($left);
    my $sr = _state($right);
    $s->{set_bits} = {
        map { $_ => 1 } grep { !$sr->{set_bits}{$_} } keys %{ $sl->{set_bits} }
    };
    return;
}

sub And {
    my ($self, $left, $right) = @_;
    my $s  = _state($self);
    my $sl = _state($left);
    my $sr = _state($right);
    $s->{set_bits} = {
        map { $_ => 1 } grep { $sr->{set_bits}{$_} } keys %{ $sl->{set_bits} }
    };
    return;
}

sub Or {
    my ($self, $left, $right) = @_;
    my $s  = _state($self);
    my $sl = _state($left);
    my $sr = _state($right);
    die "Bit::Vector::Or(): set size mismatch\n"
        unless $s->{bits} == $sl->{bits} && $s->{bits} == $sr->{bits};
    $s->{set_bits} = {
        %{ $sl->{set_bits} },
        %{ $sr->{set_bits} },
    };
    return;
}

sub Xor {
    my ($self, $left, $right) = @_;
    my $s  = _state($self);
    my $sl = _state($left);
    my $sr = _state($right);
    die "Bit::Vector::Xor(): set size mismatch\n"
        unless $s->{bits} == $sl->{bits} && $s->{bits} == $sr->{bits};
    my %res;
    for my $k (keys %{ $sl->{set_bits} }) {
        $res{$k} = 1 unless $sr->{set_bits}{$k};
    }
    for my $k (keys %{ $sr->{set_bits} }) {
        $res{$k} = 1 unless $sl->{set_bits}{$k};
    }
    $s->{set_bits} = \%res;
    return;
}

sub equal {
    my ($self, $other) = @_;
    my $s1 = _state($self);
    my $s2 = _state($other);
    die "Bit::Vector::equal(): bit vector size mismatch\n"
        unless $s1->{bits} == $s2->{bits};
    my @k1 = keys %{ $s1->{set_bits} };
    my @k2 = keys %{ $s2->{set_bits} };
    return 0 unless @k1 == @k2;
    for my $k (@k1) {
        return 0 unless $s2->{set_bits}{$k};
    }
    return 1;
}

sub Norm { scalar keys %{ _state($_[0])->{set_bits} } }

sub Interval_Scan_dec {
    my ($self, $index) = @_;
    $index = _check_index('Interval_Scan_dec', $self, $index);
    my $s = _state($self);
    return unless $s->{set_bits}{$index};
    my $min = $index;
    --$min while $min > 0 && $s->{set_bits}{ $min - 1 };
    return ($min, $index);
}

sub Interval_Scan_inc {
    my ($self, $index) = @_;
    $index = _check_index('Interval_Scan_inc', $self, $index);
    my $s = _state($self);
    return unless $s->{set_bits}{$index};
    my $max = $index;
    ++$max while $max + 1 < $s->{bits} && $s->{set_bits}{ $max + 1 };
    return ($index, $max);
}

sub bit_flip {
    my ($self, $index) = @_;
    $index = _check_index('bit_flip', $self, $index);
    my $s = _state($self);
    $s->{set_bits}{$index}
        ? delete $s->{set_bits}{$index}
        : ($s->{set_bits}{$index} = 1);
    return $self->bit_test($index);
}

sub flip { shift->bit_flip(@_) }

sub bit_test {
    my ($self, $index) = @_;
    $index = _check_index('bit_test', $self, $index);
    return _state($self)->{set_bits}{$index} ? 1 : 0;
}

sub contains { shift->bit_test(@_) }
sub in       { shift->bit_test(@_) }

sub Bit_Copy {
    my ($self, $index, $bit) = @_;
    $index = _check_index('Bit_Copy', $self, $index);
    $bit ? $self->Bit_On($index) : $self->Bit_Off($index);
    return;
}

sub LSB {
    my $self = shift;
    $self->Bit_Copy(0, @_);
}

sub MSB {
    my $self = shift;
    $self->Bit_Copy(_state($self)->{bits} - 1, @_);
}

sub lsb { shift->bit_test(0) }
sub msb {
    my $self = shift;
    $self->bit_test(_state($self)->{bits} - 1);
}

sub _check_index {
    my ($method, $self, $index) = @_;
    my $s = _state($self);
    $index = 0 + $index;
    die "Bit::Vector::$method(): index out of range\n"
        unless $index >= 0 && $index < $s->{bits};
    return int $index;
}

sub _set_bits_from_value {
    my ($self) = @_;
    my $s = _state($self);
    my $binary = $s->{value}->as_bin;
    $binary =~ s/^0b//;
    my %set_bits;
    for my $index (0 .. length($binary) - 1) {
        $set_bits{$index} = 1 if substr($binary, -1 - $index, 1) eq '1';
    }
    $s->{set_bits} = \%set_bits;
}

sub _sync_value_from_bits {
    my ($self) = @_;
    my $s = _state($self);
    my @digits = (0);
    my $highest = -1;
    for my $index (keys %{ $s->{set_bits} }) {
        $highest = $index if $index > $highest;
    }
    for my $index (reverse 0 .. $highest) {
        my $carry = $s->{set_bits}{$index} ? 1 : 0;
        for my $digit (0 .. $#digits) {
            my $value = $digits[$digit] * 2 + $carry;
            $digits[$digit] = $value % 10;
            $carry = int($value / 10);
        }
        while ($carry) {
            push @digits, $carry % 10;
            $carry = int($carry / 10);
        }
    }
    $s->{value} = Math::BigInt->new(join '', reverse @digits);
}

sub _check_size {
    my ($bits) = @_;
    die "Bit::Vector: bit count must be a non-negative integer\n"
        unless defined($bits) && "$bits" =~ /\A\d+\z/;
}

1;

__END__

=head1 NAME

Bit::Vector - portable PerlOnJava compatibility core

=head1 DESCRIPTION

This implementation supplies the fixed-width construction, decimal conversion,
concatenation, and chunk-reading operations used by C<Net::Frame>.  It uses
C<Math::BigInt> so values are not limited to a Java or Perl machine word.

=cut
