import { ArrowRightOutlined, CodeOutlined, SearchOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Empty, Input, Select, Tag } from 'antd'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../../shared/api/client'
import { Busy, RequestError } from '../../shared/ui/Feedback'
import { difficulties, labPath, useActiveSession, type Difficulty, type Lab } from './api'

const colors = { BEGINNER: 'green', INTERMEDIATE: 'gold', ADVANCED: 'purple' }

export function DifficultyTag({ value }: { value: Difficulty }) {
  return <Tag color={colors[value]}>{difficulties[value]}</Tag>
}

export default function LabCatalogPage() {
  const catalog = useQuery({ queryKey: ['labs', 'catalog'], queryFn: ({ signal }) => api<Lab[]>('/labs', { signal }) })
  const active = useActiveSession().data
  const [search, setSearch] = useState('')
  const [difficulty, setDifficulty] = useState<Difficulty>()
  const term = search.trim().toLocaleLowerCase('vi')
  const labs = catalog.data?.filter((lab) => (!difficulty || lab.difficulty === difficulty) &&
    (!term || lab.title.toLocaleLowerCase('vi').includes(term))) ?? []

  return <>
    <header className="catalog-hero">
      <div>
        <h1>Thư viện bài lab</h1>
        <p>Chọn một bài lab để thực hành hạ tầng trong terminal trên trình duyệt.</p>
      </div>
      <div className="hero-console" aria-hidden="true"><i /><i /><i /><span>&gt;_</span></div>
    </header>
    <div className="catalog-toolbar">
      <Input prefix={<SearchOutlined />} placeholder="Tìm theo tên bài lab" aria-label="Tìm theo tên bài lab"
        allowClear value={search} onChange={(event) => setSearch(event.target.value)} />
      <Select placeholder="Tất cả độ khó" aria-label="Lọc theo độ khó" allowClear value={difficulty}
        options={Object.entries(difficulties).map(([value, label]) => ({ value, label }))} onChange={setDifficulty} />
    </div>
    {catalog.isPending && <Busy />}
    <RequestError error={catalog.error} retry={() => void catalog.refetch()} />
    {catalog.isSuccess && (labs.length ? <div className="lab-grid">
      {labs.map((lab) => <article className="lab-card" key={lab.slug}>
        <div className="lab-card-top"><span className="lab-symbol"><CodeOutlined /></span><DifficultyTag value={lab.difficulty} /></div>
        <h2><Link to={labPath(lab.slug)}>{lab.title}</Link></h2>
        {lab.description && <p>{lab.description}</p>}
        <Link className="lab-card-link" aria-label={`Mở bài lab ${lab.title}`} to={labPath(lab.slug)}>
          {active?.slug === lab.slug && active.status !== 'TERMINATED' ? 'Tiếp tục làm bài' : 'Xem bài lab'} <ArrowRightOutlined />
        </Link>
      </article>)}
    </div> : <Empty className="surface empty-catalog" description={catalog.data.length ? 'Không có bài lab phù hợp.' : 'Chưa có bài lab đã xuất bản.'} />)}
  </>
}
