use strict;
use warnings;
use utf8;
use Test::More;
use Encode qw(encode decode FB_CROAK);
use HTML::Parser;

# 1. Attribute values and entity expansion under utf8_mode(1)
{
    my $bytes = encode('UTF-8', q{<a href="#العربية"></a><a href="#&#x1F600;"></a>});
    my $p = HTML::Parser->new(api_version => 3);
    $p->utf8_mode(1);
    my @vals;
    $p->handler(start => sub {
        my ($attr) = @_;
        ok(!Encode::is_utf8($attr->{href}), 'attr value is unflagged byte string under utf8_mode(1)');
        push @vals, decode('UTF-8', $attr->{href}, FB_CROAK);
    }, 'attr');
    $p->parse($bytes);
    $p->eof;
    is($vals[0], '#العربية', 'raw UTF-8 attr round-trips via Encode::decode');
    is($vals[1], "#\x{1F600}", 'non-BMP entity attr expands to UTF-8 octets');
}

# 2. text, dtext, and attr byte representations and offsets under utf8_mode(1)
{
    my $html = encode('UTF-8', q{<p title="&#x1F600;é">hello &#x1F600; العربية</p>});
    my $p = HTML::Parser->new(api_version => 3, utf8_mode => 1);
    $p->handler(start => sub {
        my ($tag, $attr, $attrseq, $off, $off_end, $len) = @_;
        ok(!Encode::is_utf8($attr->{title}), 'attr title is unflagged byte string');
        is(unpack('H*', $attr->{title}), 'f09f9880c3a9', 'attr title has exact UTF-8 octets');
        is($off, 0, 'start tag offset is 0');
        is($len, 23, 'start tag byte length is 23');
        is($off_end, 23, 'start tag offset_end is 23');
    }, 'tagname,attr,attrseq,offset,offset_end,length');
    $p->handler(text => sub {
        my ($text, $dtext, $off, $len) = @_;
        ok(!Encode::is_utf8($text), 'text is unflagged byte string');
        ok(!Encode::is_utf8($dtext), 'dtext is unflagged byte string');
        is(unpack('H*', $text), '68656c6c6f2026237831463630303b20d8a7d984d8b9d8b1d8a8d98ad8a9', 'text preserves raw octets');
        is(unpack('H*', $dtext), '68656c6c6f20f09f988020d8a7d984d8b9d8b1d8a8d98ad8a9', 'dtext expands entity to UTF-8 octets');
        is($off, 23, 'text byte offset is 23');
        is($len, 30, 'text byte length is 30');
    }, 'text,dtext,offset,length');
    $p->parse($html);
    $p->eof;
}

# 3. Wide character rejection under utf8_mode(1)
{
    my $p = HTML::Parser->new(api_version => 3, utf8_mode => 1);
    eval { $p->parse("\x{2665}") };
    like($@, qr/Wide character/, 'parse() croaks on wide characters when utf8_mode(1)');
}

done_testing();
