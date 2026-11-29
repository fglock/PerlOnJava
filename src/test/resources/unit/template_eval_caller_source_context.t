use strict;
use warnings;
use Test::More tests => 4;

our @template_frames;
sub template_trace {
    my $skip = shift // 0;
    while (my @frame = caller($skip++)) {
        push @template_frames, [@frame[0, 1, 2, 3]];
    }
}

my $source = <<'PERL';
#line 1 "template-generated.tt"
sub {
    my $value = 1;
    die 'template failure';
}
PERL

my $render = eval $source;
ok(defined $render, 'generated template sub compiles');

{
    local $SIG{__DIE__} = sub { template_trace(1) };
    eval { $render->() };
}
my ($frame) = grep { $_->[1] eq 'template-generated.tt' } @template_frames;
ok(defined $frame, 'exception trace contains the template source frame');
is($frame->[2], 3, 'exception trace reports the template exception line');

my @source_lines = split /\n/, $source;
shift @source_lines; # The template compiler's #line directive is not template content.
is($source_lines[$frame->[2] - 1], "    die 'template failure';",
    'the reported line selects the template source excerpt');
