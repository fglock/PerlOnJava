use strict;
use warnings;
use Test::More;
use HTML::Parser;

{
    my @events;
    my $p = HTML::Parser->new(api_version => 3);
    $p->handler(start => sub {
        my ($tag) = @_;
        push @events, "start:$tag";
        $p->eof() if $tag eq 'pre';
    }, 'tagname');
    $p->handler(text => sub {
        my ($text) = @_;
        push @events, "text:$text";
    }, 'text');
    $p->handler(end => sub {
        my ($tag) = @_;
        push @events, "end:$tag";
    }, 'tagname');

    $p->parse('<pre>escaped &lt;x&gt; content</pre>');
    $p->eof();
    is_deeply(\@events, ['start:pre'], 'eof() inside start callback stops further event dispatch');

    # Verify parser can be reused cleanly on subsequent input
    @events = ();
    $p->parse('<div>ok</div>');
    $p->eof();
    is_deeply(\@events, ['start:div', 'text:ok', 'end:div'], 'parser can be reused after callback eof()');
}

done_testing();
