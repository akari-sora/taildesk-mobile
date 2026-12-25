//! As much HTTP/1.1 as the TailDesk apps and `curl` need. One request per connection.

use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::time::Duration;

pub struct Request {
    pub method: String,
    pub path: String,
    pub query: String,
    /// Names in lower case
    pub headers: HashMap<String, String>,
    pub body: Vec<u8>,
}

/// Large enough for a video from a phone; the body stays in memory
const MAX_BODY: usize = 1 << 30;

/// `pace` is the most bytes per second a file upload may take, so that there is progress to see
pub fn read(stream: &TcpStream, pace: Option<u64>) -> io::Result<Request> {
    let bad = |what: &str| io::Error::new(io::ErrorKind::InvalidData, what.to_string());
    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    reader.read_line(&mut line)?;
    let mut words = line.split_whitespace();
    let (method, target) = words.next().zip(words.next()).ok_or_else(|| bad("request line"))?;
    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    let (method, path, query) = (method.to_string(), path.to_string(), query.to_string());
    let mut headers = HashMap::new();
    loop {
        line.clear();
        reader.read_line(&mut line)?;
        let Some((name, value)) = line.trim_end().split_once(':') else { break };
        headers.insert(name.to_ascii_lowercase(), value.trim().to_string());
    }
    let mut body = Vec::new();
    let mut take = |reader: &mut BufReader<&TcpStream>, count: usize| -> io::Result<()> {
        if count > MAX_BODY - body.len() {
            return Err(bad("body too large"));
        }
        let mut left = count;
        while left > 0 {
            let step = left.min(64 << 10);
            let start = body.len();
            body.resize(start + step, 0);
            reader.read_exact(&mut body[start..])?;
            left -= step;
            if let Some(pace) = pace.filter(|_| path == "/api/files/upload") {
                std::thread::sleep(Duration::from_secs_f64(step as f64 / pace as f64));
            }
        }
        Ok(())
    };
    if headers.get("transfer-encoding").is_some_and(|v| v.eq_ignore_ascii_case("chunked")) {
        loop {
            line.clear();
            reader.read_line(&mut line)?;
            let size = usize::from_str_radix(line.trim(), 16).map_err(|_| bad("chunk size"))?;
            take(&mut reader, size)?;
            line.clear();
            reader.read_line(&mut line)?;
            if size == 0 {
                break;
            }
        }
    } else {
        let length = headers.get("content-length").and_then(|v| v.parse().ok()).unwrap_or(0usize);
        take(&mut reader, length)?;
    }
    Ok(Request { method, path, query, headers, body })
}

/// `pace` as in [`read`]
pub fn write(
    mut stream: &TcpStream, status: u16, headers: &[(&str, String)], body: &[u8], pace: Option<u64>,
) -> io::Result<()> {
    let mut head = format!("HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n", body.len());
    for (name, value) in headers {
        head += &format!("{name}: {value}\r\n");
    }
    head += "\r\n";
    stream.write_all(head.as_bytes())?;
    let Some(pace) = pace else { return stream.write_all(body) };
    for part in body.chunks(64 << 10) {
        stream.write_all(part)?;
        std::thread::sleep(Duration::from_secs_f64(part.len() as f64 / pace as f64));
    }
    Ok(())
}

pub fn percent_decoded(text: &str) -> String {
    let mut out = Vec::with_capacity(text.len());
    let mut bytes = text.bytes();
    while let Some(b) = bytes.next() {
        let hex = |b: Option<u8>| b.and_then(|b| (b as char).to_digit(16)).unwrap_or(0) as u8;
        out.push(if b == b'%' { hex(bytes.next()) << 4 | hex(bytes.next()) } else { b });
    }
    String::from_utf8_lossy(&out).into_owned()
}
